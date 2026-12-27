package server

import support.ToolSpecBase
import spock.lang.Unroll

class AppClonerSafetyParitySpec extends ToolSpecBase {

    @Unroll
    def "modern #operation ends without staging when the hub shows an import failure"() {
        given:
        Map cloner = stubCloner(900, 100, [linked: true, error: "<span class='text-hubitat-danger'>Error importing:</span> java.lang.Exception: App type not found"])
        def tool = "hub_${operation}_native_app".toString()
        def rec = [outerTool: tool, leafTool: tool, checkpoint: [
            phase: "${operation}_commit".toString(), clonerAppId: 900,
            sourceAppId: 100, originalSourceId: 100, parentAppId: 21,
            originalLabel: 'Source', stageDisabled: true
        ]]

        when:
        def result = operation == 'clone' ? script._mrtrCloneNativeAppSlice(rec, [:]) :
            script._mrtrImportNativeAppSlice(rec, [:])

        then:
        result.success == false
        result.isError == true
        !result.containsKey('__mrtrContinue')
        result.error == 'The App Cloner created no app: Error importing: java.lang.Exception: App type not found'
        clonerClicks(cloner, 'importNow') == 1
        cloner.deleted == ['/installedapp/forcedelete/900/quiet']

        where:
        operation << ['clone', 'import']
    }

    @Unroll
    def "modern #operation carries discovered descendants and enumeration failures into staging (fallback=#fallback)"() {
        given:
        def disabled = []
        def cleaned = stubCloner(900, 100, [linked: true, created: [200: 21, 201: 200]]).deleted
        hubGet.register('/hub2/appsList') {
            if (fallback) throw new IOException('tree unavailable')
            '{"apps":[{"data":{"id":200},"children":[{"data":{"id":201}}]}]}'
        }
        hubGet.register('/installedapp/configure/json/200') { '{"app":{"id":200},"childApps":[{"id":201}]}' }
        hubGet.register('/installedapp/configure/json/201') { throw new IOException('child unreadable') }
        script.metaClass.toolSetAppDisabled = { Map args -> disabled << args.appId; [success: true] }
        def tool = "hub_${operation}_native_app".toString()
        def rec = [outerTool: tool, leafTool: tool, checkpoint: [
            phase: "${operation}_commit".toString(), clonerAppId: 900,
            sourceAppId: 100, originalSourceId: 100, parentAppId: 21,
            originalLabel: 'Source', stageDisabled: true
        ]]

        when:
        def waiting = operation == 'clone' ? script._mrtrCloneNativeAppSlice(rec, [:]) :
            script._mrtrImportNativeAppSlice(rec, [:])

        then: 'commit discovers the subtree without disabling or cleaning up early'
        waiting.__mrtrContinue.checkpoint.phase == 'stage_disable'
        waiting.__mrtrContinue.checkpoint.newAppId == 200
        disabled == []
        cleaned == []

        when:
        rec.checkpoint = waiting.__mrtrContinue.checkpoint
        def result = operation == 'clone' ? script._mrtrCloneNativeAppSlice(rec, [:]) :
            script._mrtrImportNativeAppSlice(rec, [:])

        then: 'both slices use the real plan and preserve its incomplete-enumeration verdict'
        disabled == [200, 201]
        result.newAppId == 200
        result.stagedDisabled == [200, 201]
        result.success == !fallback
        (result.isError == true) == fallback
        (result.stageFailures ?: [])*.appId == (fallback ? [201] : [])
        !fallback || result.error.contains('do NOT re-issue')
        cleaned == ['/installedapp/forcedelete/900/quiet']

        where:
        [operation, fallback] << [['clone', 'import'], [false, true]].combinations()
    }

    def "modern staging failure identifies an enabled new app and a nonduplicating remedy"() {
        given:
        def cleaned = []
        script.metaClass.toolSetAppDisabled = { Map args -> [success: false, error: 'denied'] }
        script.metaClass.hubInternalGetRaw = { String path, Map params = null, Integer timeout = 30 ->
            cleaned << path
            [status: 302]
        }
        def cp = [newAppId: 200, clonerAppId: 900, stageTargets: [200],
                  stageFailures: [], stagedDisabled: [], baseResult: [success: true, newAppId: 200]]

        when:
        def result = script._mrtrAppClonerStageSlice(cp, 'clone')

        then:
        result.success == false
        result.isError == true
        result.partial == true
        result.stageFailures*.appId == [200]
        result.error.contains('NEW APP ITSELF (200)')
        result.error.contains('do NOT re-issue')
        result.error.contains('hub_set_app_disabled')
        cleaned == ['/installedapp/forcedelete/900/quiet']
    }

    def "staging continuation keeps prior failures and never repeats an attempted disable"() {
        given:
        def disabled = []
        def cleaned = []
        boolean overBudget = true
        script.metaClass._timeBudgetExceeded = { Long start -> overBudget }
        script.metaClass.toolSetAppDisabled = { Map args ->
            disabled << args.appId
            args.appId == 200 ? [success: false, error: 'denied'] : [success: true]
        }
        script.metaClass.hubInternalGetRaw = { String path, Map params = null, Integer timeout = 30 ->
            cleaned << path
            [status: 302]
        }
        def cp = [phase: 'stage_disable', newAppId: 200, clonerAppId: 900,
                  stageTargets: [200, 201, 202], stageFailures: [], stagedDisabled: [],
                  baseResult: [success: true, newAppId: 200]]

        when:
        def waiting = script._mrtrAppClonerStageSlice(cp, 'import')

        then:
        disabled == [200]
        cleaned == []
        cp.stageTargets == [201, 202]
        cp.stageFailures*.appId == [200]
        waiting.__mrtrContinue.kind == 'import_native_app'
        waiting.__mrtrContinue.checkpoint.stageTargets == [201, 202]

        when:
        overBudget = false
        def terminal = script._mrtrAppClonerStageSlice(cp, 'import')

        then:
        disabled == [200, 201, 202]
        terminal.success == false
        terminal.stagedDisabled == [201, 202]
        terminal.stageFailures*.appId == [200]
        terminal.error.contains('NEW APP ITSELF (200)')
        cleaned == ['/installedapp/forcedelete/900/quiet']
    }
}
