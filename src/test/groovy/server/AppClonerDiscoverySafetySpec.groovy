package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.ToolSpecBase

class AppClonerDiscoverySafetySpec extends ToolSpecBase {

    def setup() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    @Unroll
    def "#era clone refuses a #scenario parent identity before any wizard request"() {
        given:
        Map sourceApp = [id: 100, label: 'Source Rule']
        if (scenario != 'missing') sourceApp.parentAppId = parentValue
        hubGet.register('/installedapp/configure/json/100') {
            JsonOutput.toJson([app: sourceApp, childApps: []])
        }
        List opened = []
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            opened << path
            [status: 302]
        }
        Map args = [sourceAppId: 100, confirm: true, stageDisabled: true, newName: 'Requested Copy']
        Map rec = [outerTool: 'hub_clone_native_app', leafTool: 'hub_clone_native_app']

        when:
        if (era == 'modern') script._mrtrCloneNativeAppSlice(rec, args)
        else script.toolCloneNativeApp(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('no numeric parentAppId')
        opened == []
        !rec.containsKey('continuation')

        where:
        [era, scenario, parentValue] << ['legacy', 'modern'].collectMany { mode ->
            [['missing', null], ['null', null], ['nonnumeric', 'unknown'],
             ['empty', ''], ['fractional', 21.5], ['overflowing', '2147483648']].collect {
                [mode, it[0], it[1]]
            }
        }
    }

    @Unroll
    def "#era #operation takes the new app from the cloner's state and never reads the parent's page"() {
        given: "a cloner whose importedAppId names the parent, as a hub showed for a paused rule"
        hubGet.register('/installedapp/configure/json/100') {
            JsonOutput.toJson([app: [id: 100, label: 'Source Rule', parentAppId: 21], childApps: []])
        }
        Map cloner = stubCloner(900, 100, [created: [5001: 21, 5002: 5001]])

        when:
        def result = runCloner(era, operation, [newName: 'Requested Copy'])

        then:
        cloner.state.importedAppId == 21
        result.success == true
        result.newAppId == 5001
        clonerClicks(cloner, 'importNow') == 1
        !hubGet.calls.any { it.path == '/installedapp/configure/json/21' }
        cloner.deleted == ['/installedapp/forcedelete/900/quiet']

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    @Unroll
    def "#era #operation that fails while the cloner opens returns how to go on and removes the copy"() {
        given:
        hubGet.register('/installedapp/configure/json/100') {
            JsonOutput.toJson([app: [id: 100, label: 'Source Rule', parentAppId: 21], childApps: []])
        }
        Map cloner = stubCloner(900, 100)
        hubGet.register('/apps/api/900/app/100') { throw new IOException('hub read failed') }

        when:
        def result = runCloner(era, operation, [:])

        then:
        result.success == false
        result.error.contains('source-context render failed')
        result.note.startsWith('No app was created or changed. Call again.')
        cloner.posts == []
        cloner.deleted == ['/installedapp/forcedelete/900/quiet']

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    @Unroll
    def "#era #operation whose hub stops answering #moment is reported #outcome"() {
        given:
        hubGet.register('/installedapp/configure/json/100') {
            JsonOutput.toJson([app: [id: 100, label: 'Source Rule', parentAppId: 21], childApps: []])
        }
        Map cloner = stubCloner(900, 100, [created: [5001: 21]])
        cloner.unanswered = { Map body -> sent ? cloner.state.importNow : body.keySet().any { it.startsWith('_action_href_name') } }

        when:
        def result = runCloner(era, operation, [:])

        then:
        result.success == false
        result.error.contains('read timed out')
        (result.outcomeUnknown == true) == sent
        (result.partial == true) == sent
        result.note.contains(sent ? 'a new app may exist' : 'No app was created or changed')
        cloner.deleted == ['/installedapp/forcedelete/900/quiet']

        where:
        [era, operation, sent] << [['legacy', 'modern'], ['clone', 'import'], [false, true]].combinations()
        moment = sent ? 'after the import was sent' : 'before the import was sent'
        outcome = sent ? 'as possibly done' : 'as not done'
    }

    @Unroll
    def "#era staged #operation that lands under another parent disables what the hub made (refused: #refused)"() {
        given: "a controller and its child under 304 while 40 was expected, listed child first as a hub did"
        hubGet.register('/installedapp/configure/json/100') {
            JsonOutput.toJson([app: [id: 100, label: 'Hint Rule', parentAppId: 40], childApps: []])
        }
        Map cloner = stubCloner(1214, 100, [created: [1216: 1215, 1215: 304]])
        List attempted = []
        script.metaClass.toolSetAppDisabled = { Map a ->
            attempted << a.appId
            a.appId == refused ? [success: false, error: 'denied'] : [success: true]
        }

        when:
        def result = runCloner(era, operation, [stageDisabled: true])

        then: "the existing parent 304 is never touched"
        attempted == [1216, 1215]
        result.success == false
        result.partial == true
        result.importedAppIds == [1216, 1215]
        result.stagedDisabled == [1216, 1215].findAll { it != refused }
        (result.stageFailures ?: [])*.appId == (refused ? [refused] : [])
        result.error.contains('none of them under parent 40')
        result.error.contains(refused ? "app(s) ${refused} are still ENABLED" : 'all of them are disabled')
        cloner.deleted == ['/installedapp/forcedelete/1214/quiet']

        where:
        [era, operation, refused] << [['legacy', 'modern'], ['clone', 'import'], [null, 1215]].combinations()
    }

    // The tool's result; the modern era runs every slice, carrying the checkpoint from one to the next.
    private Map runCloner(String era, String operation, Map extra) {
        Map args = [confirm: true] + extra + (operation == 'clone' ? [sourceAppId: 100] : [parentHintAppId: 100,
            jsonContent: JsonOutput.toJson([appReplacements: ['100': [appLabel: 'Source Rule']], deviceReplacements: [:]])])
        if (era == 'legacy') return operation == 'clone' ? script.toolCloneNativeApp(args) : script.toolImportNativeApp(args)
        String tool = "hub_${operation}_native_app".toString()
        Map rec = [outerTool: tool, leafTool: tool]
        Map result = null
        for (int slice = 0; slice < 4; slice++) {
            result = operation == 'clone' ? script._mrtrCloneNativeAppSlice(rec, args) : script._mrtrImportNativeAppSlice(rec, args)
            if (!result.__mrtrContinue) break
            rec.checkpoint = result.__mrtrContinue.checkpoint
        }
        return result
    }
}
