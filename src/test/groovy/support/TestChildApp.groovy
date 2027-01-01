package support

import me.biocomp.hubitat_ci.api.common_api.EventSubscriptionWrapper
import me.biocomp.hubitat_ci.api.common_api.InstalledAppWrapper
import me.biocomp.hubitat_ci.api.hub.AppAtomicState

/**
 * Child-app-like class for server rule tool specs. Implements the
 * InstalledAppWrapper trait — addChildApp() on AppExecutor returns that
 * type, so the Mock's stub response needs to satisfy the cast.
 *
 * Exposes the MCP Rule surface the server reads: updateRuleFromParent,
 * getRuleData. Standard InstalledAppWrapper methods are given no-op
 * defaults (overridable via Spy/Spock when a spec cares).
 */
class TestChildApp implements InstalledAppWrapper {
    Long id
    String label
    String name = 'MCP Rule'
    Map<String, Object> settingsStore = [:]
    // removeSetting and Map updateSetting calls in order, for specs that check the write sequence.
    List<List<String>> settingWrites = []
    Map<String, Object> ruleData = [triggers: [], conditions: [], actions: []]
    Map<String, Object> stateStore = [:]
    // A spec sets this to make Map-valued updateSetting calls fail (a settings write the hub refuses).
    RuntimeException updateSettingFailure = null

    // --- MCP Rule child-app surface (called by the server) ---

    void updateRuleFromParent(Map data) {
        if (data?.triggers != null) ruleData.triggers = data.triggers
        if (data?.conditions != null) ruleData.conditions = data.conditions
        if (data?.actions != null) ruleData.actions = data.actions
        // Scalar fields the production server passes through updateRuleFromParent
        // (see toolCreateRule in hubitat-mcp-server.groovy). Storing them on the
        // mock lets specs assert on post-call state like `enabled == false`
        // (e.g. clone_rule's force-disable step in toolCloneRule).
        if (data?.containsKey('enabled')) ruleData.enabled = data.enabled
        if (data?.conditionLogic != null) ruleData.conditionLogic = data.conditionLogic
        if (data?.localVariables != null) ruleData.localVariables = data.localVariables
        if (data?.containsKey('testRule')) ruleData.testRule = data.testRule
    }

    Map getRuleData() {
        return ruleData
    }

    // --- InstalledAppWrapper trait — minimal defaults ---

    @Override Long getAppTypeId() { return 0L }
    @Override String getInstallationState() { return 'complete' }
    @Override Long getParentAppId() { return null }
    @Override List<EventSubscriptionWrapper> getSubscriptions() { return [] }
    @Override void updateLabel(String newLabel) { this.label = newLabel }
    @Override void clearSetting(String settingName) { settingsStore.remove(settingName) }
    @Override void removeSetting(String settingName) { settingWrites << ['removeSetting', settingName]; settingsStore.remove(settingName) }
    @Override void updateSetting(String settingName, Boolean val) { settingsStore[settingName] = val }
    @Override void updateSetting(String settingName, Date val) { settingsStore[settingName] = val }
    @Override void updateSetting(String settingName, Double val) { settingsStore[settingName] = val }
    @Override void updateSetting(String settingName, List val) { settingsStore[settingName] = val }
    @Override void updateSetting(String settingName, Long val) { settingsStore[settingName] = val }
    @Override void updateSetting(String settingName, Map val) {
        if (updateSettingFailure != null) throw updateSettingFailure
        settingWrites << ['updateSetting', settingName]
        settingsStore[settingName] = val
    }
    @Override void updateSetting(String settingName, String val) { settingsStore[settingName] = val }
    @Override AppAtomicState getAtomicState() { return null }
    @Override Object getSetting(String name) { return settingsStore[name] }
    @Override Map getState() { return stateStore }
    @Override void saveState() {}
    @Override void setAtomicState(AppAtomicState s) {}
    @Override void setState(Map s) { this.stateStore = s }
}
