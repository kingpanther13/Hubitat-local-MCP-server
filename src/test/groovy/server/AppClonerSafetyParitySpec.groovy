package server

import support.FakeAppCloner
import support.ToolSpecBase
import spock.lang.Unroll

class AppClonerSafetyParitySpec extends ToolSpecBase {

    private Map slice(String operation, Map rec) { script._mrtrAppClonerSlice(operation, rec, rec.args ?: [:]) }

    private Map record(String operation) {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        String tool = "hub_${operation}_native_app".toString()
        [outerTool: tool, leafTool: tool, args: [confirm: true, stageDisabled: true] +
            (operation == 'clone' ? [appId: 100] : [jsonContent: FakeAppCloner.exportOf(100, 'Source Rule')])]
    }

    @Unroll
    def "modern #operation reports that requested staging could not run on a discovery miss"() {
        given:
        def cloner = new FakeAppCloner(script, hubGet)
        cloner.creates = [:]
        def rec = record(operation)
        rec.checkpoint = slice(operation, rec).__mrtrContinue.checkpoint

        when:
        def result = slice(operation, rec)

        then:
        result.success == false
        result.stagedDisabled == []
        result.error.contains('stageDisabled was requested but could NOT run')
        result.error.contains('ENABLED and live')
        result.error.contains('hub_set_app_disabled')
        cloner.deleted == [FakeAppCloner.CLONER]

        where:
        operation << ['clone', 'import']
    }

    @Unroll
    def "modern #operation carries the new app and its descendants into staging"() {
        given:
        def cloner = new FakeAppCloner(script, hubGet)
        cloner.creates = [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21], 4251: [name: 'Child', type: 'Child', parentId: 4250]]
        def rec = record(operation)

        when:
        rec.checkpoint = slice(operation, rec).__mrtrContinue.checkpoint

        then: 'the first slice only opens the cloner'
        rec.checkpoint.phase == 'commit'
        cloner.clicks('importNow').isEmpty()
        cloner.deleted.isEmpty()

        when:
        def waiting = slice(operation, rec)

        then: 'the commit finds the subtree without disabling or cleaning up early'
        waiting.__mrtrContinue.checkpoint.phase == 'stage_disable'
        waiting.__mrtrContinue.checkpoint.newAppId == 4250
        cloner.disabled.isEmpty()
        cloner.deleted.isEmpty()

        when:
        rec.checkpoint = waiting.__mrtrContinue.checkpoint
        def result = slice(operation, rec)

        then:
        result.success == true
        result.newAppId == 4250
        result.stagedDisabled == [4250, 4251]
        cloner.disabled == [4250, 4251]
        cloner.deleted == [FakeAppCloner.CLONER]

        where:
        operation << ['clone', 'import']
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
