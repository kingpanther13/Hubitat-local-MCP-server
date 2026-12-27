package server

import support.TestLocation
import support.TestDevice
import support.ToolSpecBase
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Shared

/**
 * Issue #257 hub_manage_radio gateway — full Z-Wave/Zigbee/Matter/Thread radio surface.
 *
 * Structural guards (gateway wiring, tool presence, annotation classification) and per-tool
 * behaviour (endpoint paths, confirm gating, argument refusals), plus hub_call_destructive_ops
 * (hub_manage_destructive_ops: radio resets and firmware, network and cloud). The channel-scan continuation
 * lives in HealthMrtrSpec. Radio dispatch reads location.hub, so wire a non-null TestLocation.
 */
class RadioGatewaySpec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    // Write master + a recent backup so requireDestructiveConfirm(confirm) passes.
    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches the harness's fixed now()
    }

    /** Carries an HTTP status the way HttpResponseException does (duck-typed e.response.status). */
    private static class FakeHttpException extends RuntimeException {
        final def response
        FakeHttpException(int status, String message = null) {
            super(message ?: "HTTP ${status}")
            this.response = [status: status]
        }
    }

    // GET /hub/threadDetails/json on 2.5.3.149, a C-7 without a Thread chip and Thread disabled.
    static final String THREAD_DETAILS = '{"enabled":false,"threadRcpDetected":false,"threadRcpVersion":null,"zigbeeEzspDetected":false,"runtimeInstalled":false,"ready":false,"matterEnabled":false,"matterOnline":false,"running":false,"otbrRunning":false,"threadInterfacePresent":false,"otbrLeader":false,"otbrAttached":false,"threadState":"unknown","threadChannel":null,"defaultThreadChannel":25,"threadChannelChangeDelayMs":300000,"threadChannelChangeInProgress":false,"threadChannelChangeRemainingMs":0,"requestedThreadChannel":null,"borderRouterDataset":null,"borderRouterDatasetConfigured":false,"threadMatterDevicesPresent":false,"threadNetworkResetWarningRequired":false,"backboneInterface":"eth0","status":"Disabled","lastStateUpdated":0,"borderRouterDiscoveryRunning":false,"borderRouters":[],"borderRouterDiscovery":{"running":false,"lastScanCompletedAt":0,"lastScanServiceCount":0,"lastScanError":"","borderRouterCount":0},"extraBreadcrumb":"Thread details"}'
    static final String THREAD_PATH = '/hub/threadDetails/json'
    // The same hub with its border router running and a Thread network formed: what a detach or reset needs.
    static final String THREAD_FORMED = THREAD_DETAILS.replace('"otbrRunning":false', '"otbrRunning":true')
        .replace('"borderRouterDatasetConfigured":false', '"borderRouterDatasetConfigured":true')
    // /hub2/networkConfiguration with both links up: the keys the hub's Network page reads to offer the disconnects.
    static final String NET_BOTH = '{"hasEthernet":true,"lanAddr":"192.168.1.20","hasWiFi":true,"wlanAddr":"192.168.1.21","wifiNetwork":"Home"}'

    // The Z-Wave details a node action reads first: the stack, and the nodes the hub lists.
    private void zwaveNodes(boolean js, List<Integer> nodes) {
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: js, nodes: nodes.collect { [nodeId: it] }]) }
    }

    // Zigbee details as the hub answers them: enabled, and the page's showReboot/showRebuild flags.
    private void zigbeeDetails(Map over = [:]) {
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, showReboot: true, showRebuild: true] + over) }
    }

    private Map gw() { script.getGatewayConfig() }
    private List allNames() { script.getAllToolDefinitions()*.name }

    // ---- Gateway wiring ----

    def "hub_manage_radio gateway exists and carries the radio write tools"() {
        expect:
        gw().containsKey('hub_manage_radio')
        gw()['hub_manage_radio'].tools.containsAll([
            'hub_set_zwave', 'hub_call_zwave', 'hub_set_zigbee', 'hub_call_zigbee', 'hub_call_matter'
        ])
        !gw()['hub_manage_radio'].tools.contains('hub_call_thread')
        !allNames().contains('hub_call_thread')
    }

    def "executeTool routes the hub_manage_radio gateway NAME to handleGateway (regression: missing dispatch case)"() {
        given:
        settingsMap.useGateways = true   // gateway mode -> the no-tool call returns the sub-tool catalog
        settingsMap.enableRead = true
        settingsMap.enableWrite = true

        when:
        def r = script.executeTool('hub_manage_radio', [:])

        then:
        // Was 'Unknown tool: hub_manage_radio' when the gateway lacked an executeTool dispatch case.
        def text = JsonOutput.toJson(r)
        !text.contains('Unknown tool')
        text.contains('hub_set_zwave')
        text.contains('hub_call_zwave')
    }

    def "hub_get_radio_details is multi-gateway and never stranded (reachable read-only)"() {
        when:
        def g = gw()

        then:
        // present in its write gateways AND in a pure-read gateway (AGENTS.md: no read stranded in manage_)
        g['hub_manage_radio'].tools.contains('hub_get_radio_details')
        g['hub_read_diagnostics'].tools.contains('hub_get_radio_details')
    }

    def "the destructive ops tool lives ONLY in hub_manage_destructive_ops, not hub_manage_radio"() {
        when:
        def g = gw()

        then:
        g['hub_manage_destructive_ops'].tools.contains('hub_call_destructive_ops')
        !g['hub_manage_radio'].tools.contains('hub_call_destructive_ops')
    }

    def "the old hub_call_destructive_radio name is fully gone (hard rename, no alias)"() {
        expect:
        !allNames().contains('hub_call_destructive_radio')
        allNames().contains('hub_call_destructive_ops')
        !gw()['hub_manage_destructive_ops'].tools.contains('hub_call_destructive_radio')
    }

    def "hub_call_zwave_repair is absorbed into hub_call_zwave (old tool gone, new tool present)"() {
        expect:
        !allNames().contains('hub_call_zwave_repair')
        allNames().contains('hub_call_zwave')
    }

    def "every new radio tool is defined exactly once"() {
        given:
        def names = allNames()

        expect:
        ['hub_set_zwave', 'hub_call_zwave', 'hub_set_zigbee', 'hub_call_zigbee',
         'hub_call_matter', 'hub_call_destructive_ops'].each { t ->
            assert names.count { it == t } == 1 : "${t} should be defined exactly once"
        }
    }

    // ---- Annotation classification ----

    def "radio reads are readOnly; set_* are idempotent writes; call_*/destructive are not"() {
        when:
        def readOnly = script.getReadOnlyToolNames()
        def idempotent = script.getIdempotentToolNames()

        then:
        readOnly.contains('hub_get_radio_details')
        !readOnly.contains('hub_set_zwave')
        !readOnly.contains('hub_call_destructive_ops')

        and: 'set_* config writes are idempotent (the zwaveJs switch skips a matching stack); call_* operations are not'
        idempotent.contains('hub_set_zwave')
        idempotent.contains('hub_set_zigbee')
        !idempotent.contains('hub_call_zwave')
        !idempotent.contains('hub_call_zigbee')
        !idempotent.contains('hub_call_matter')
        !idempotent.contains('hub_call_destructive_ops')
    }

    def "radio tools are closed-world except hub_call_zwave, whose backup import fetches a URL"() {
        when:
        def openWorld = script.getOpenWorldToolNames()

        then:
        ['hub_set_zwave', 'hub_set_zigbee', 'hub_call_zigbee',
         'hub_call_matter', 'hub_call_destructive_ops', 'hub_get_radio_details'].each { t ->
            assert !openWorld.contains(t) : "${t} should be closed-world (openWorld=false)"
        }
        openWorld.contains('hub_call_zwave')
    }

    // ---- Display meta (every tool + the new gateway need an entry) ----

    def "every new radio tool + the gateway has a display-meta entry"() {
        when:
        def meta = script.getToolDisplayMeta()

        then:
        ['hub_set_zwave', 'hub_call_zwave', 'hub_set_zigbee', 'hub_call_zigbee',
         'hub_call_matter', 'hub_call_destructive_ops', 'hub_manage_radio'].each { t ->
            assert meta[t]?.title : "${t} needs a display-meta title"
        }
    }

    // ---- Safety gates (throw BEFORE any hub call — no stubs needed) ----

    def "hub_set_zwave requires enabled and/or config"() {
        when: script.toolSetZwave([:])
        then: thrown(IllegalArgumentException)
    }

    def "hub_set_zwave disable is confirm-gated"() {
        when: script.toolSetZwave([enabled: false])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_set_zigbee channel without powerLevel is rejected"() {
        when: script.toolSetZigbee([channel: 20])
        then: thrown(IllegalArgumentException)
    }

    def "hub_call_zwave requires an action"() {
        when: script.toolCallZwave([:])
        then: thrown(IllegalArgumentException)
    }

    def "hub_call_zwave per-node action '#action' requires nodeId"() {
        when: script.toolCallZwave([action: action])
        then: thrown(IllegalArgumentException)
        where: action << ['repair_node', 'node_refresh', 'node_rediscover', 'node_reinitialize', 'node_replace', 'node_ping']
    }

    def "hub_call_zwave exclusion_start is confirm-gated"() {
        when: script.toolCallZwave([action: 'exclusion_start'])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_call_zwave node_remove is confirm-gated"() {
        when: script.toolCallZwave([action: 'node_remove', nodeId: '7'])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_call_zwave grant_keys requires securityKeys; smartstart_delete requires nodeDsk"() {
        when: script.toolCallZwave([action: 'grant_keys'])
        then: thrown(IllegalArgumentException)

        when: script.toolCallZwave([action: 'smartstart_delete'])
        then: thrown(IllegalArgumentException)
    }

    def "hub_call_matter pair requires setupCode; open_pairing_window requires nodeId; disable is confirm-gated"() {
        when: script.toolCallMatter([action: 'pair'])
        then: thrown(IllegalArgumentException)

        when: script.toolCallMatter([action: 'open_pairing_window'])
        then: thrown(IllegalArgumentException)

        when: script.toolCallMatter([action: 'disable'])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_call_destructive_ops requires confirm before any hub call"() {
        when: script.toolCallDestructiveOps([target: 'zwave', action: 'reset'])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_call_destructive_ops rejects a firmware action on the wrong radio, listing that radio's actions"() {
        given: enableWrite()   // sets Write master + a recent backup so requireDestructiveConfirm passes
        when: script.toolCallDestructiveOps([target: 'zigbee', action: 'device_firmware_start', confirm: true, nodeId: '5', fileName: 'fw.bin'])
        then:
        def e = thrown(IllegalArgumentException)
        e.message == "Unknown action 'device_firmware_start' for target 'zigbee'. Valid: reset, zigbee_firmware."
        hubGet.calls.isEmpty()
    }

    // ---- Endpoint smokes (no-query paths, robust to query-match nuances) ----

    def "hub_set_zwave enabled=true hits /hub/zwave/enable/true"() {
        given:
        hubGet.register('/hub/zwave/enable/true') { p -> 'ok' }
        when:
        def r = script.toolSetZwave([enabled: true])
        then:
        r.success == true
        r.radio == 'zwave'
        r.enabled == true
    }

    def "hub_call_zwave repair_cancel hits /hub/zwaveCancelRepair"() {
        given:
        hubGet.register('/hub/zwaveCancelRepair') { p -> 'cancelled' }
        when:
        def r = script.toolCallZwave([action: 'repair_cancel'])
        then:
        r.success == true
        r.action == 'repair_cancel'
    }

    def "hub_call_zigbee rebuild_network hits /hub/rebuildZigbeeNetwork with a disruption warning"() {
        given:
        zigbeeDetails()
        hubGet.register('/hub/rebuildZigbeeNetwork') { p -> 'done' }
        when:
        def r = script.toolCallZigbee([action: 'rebuild_network'])
        then:
        r.success == true
        r.warning?.toLowerCase()?.contains('unresponsive')
    }

    // Answers hubs gave on 2.5.3.161: Z-Wave true with the radio on and false on a hub with no
    // Z-Wave radio; Zigbee and Matter {"success":true}.
    def "hub_call_destructive_ops reset #target reports the hub's answer #answer"() {
        given:
        enableWrite()   // recent backup so requireDestructiveConfirm passes
        hubGet.register("/hub/${target}Details/json".toString()) { p -> '{"enabled":true}' }
        hubGet.register(path) { p -> answer }
        when:
        def r = script.toolCallDestructiveOps([target: target, action: 'reset', confirm: true])
        then:
        r.success == ok
        r.target == target
        r.response == new JsonSlurper().parseText(answer)
        if (ok) {
            assert r.warning.toLowerCase().contains('irreversible')
        } else {
            assert r.error == "The hub reported that the ${target} reset failed."
            assert r.note == "hub_get_radio_details(radio='${target}') shows whether the radio is enabled and which devices are still paired."
            assert !r.containsKey('message') && !r.containsKey('warning')
        }
        where:
        target   | path                   | answer             | ok
        'zwave'  | '/hub/zwave/resetJson' | 'true'             | true
        'zwave'  | '/hub/zwave/resetJson' | 'false'            | false
        'zigbee' | '/hub/zigbee/reset'    | '{"success":true}' | true
        'matter' | '/hub/matter/reset'    | '{"success":true}' | true
    }

    def "hub_call_destructive_ops reset refuses an unknown target before any hub call"() {
        given:
        enableWrite()
        when:
        script.toolCallDestructiveOps([target: 'bogus', action: 'reset', confirm: true])
        then:
        def e = thrown(IllegalArgumentException)
        e.message == "Unknown target 'bogus'. Valid: zwave, zigbee, matter, thread, network, cloud."
        hubGet.calls.isEmpty()
    }

    // The hub answers {"success":true} with the radio off (2.5.3.161), and its pages offer Reset only while it is on.
    def "a #target reset with the radio off is not sent"() {
        given:
        enableWrite()
        hubGet.register("/hub/${target}Details/json".toString()) { p -> '{"enabled":false}' }
        hubGet.register("/hub/${target}/reset".toString()) { p -> '{"success":true}' }
        when:
        def r = script.toolCallDestructiveOps([target: target, action: 'reset', confirm: true])
        then:
        r.success == false
        r.error == "Not sent: ${name} is disabled. Nothing was changed."
        r.note == "The hub offers the reset only while the radio is enabled in hub_get_radio_details(radio='${target}')."
        hubGet.calls*.path == ["/hub/${target}Details/json".toString()]
        where:
        target   | name
        'zigbee' | 'Zigbee'
        'matter' | 'Matter'
    }

    def "a Z-Wave reset the hub answers false to is an isError result through dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/hub/zwave/resetJson') { p -> 'false' }
        when:
        def response = mcpDriver.callTool('hub_call_destructive_ops', [target: 'zwave', action: 'reset', confirm: true])
        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).success == false
        mcpDriver.parseInner(response).response == false
        where:
        useGateways << [true, false]
    }

    // ---- target=network (disconnect) + target=cloud (disable/enable) ----

    def "hub_call_destructive_ops network disconnect_wifi hits /hub/advanced/disconnectWiFi"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { p -> NET_BOTH }
        hubGet.register('/hub/advanced/disconnectWiFi') { p -> '' }   // the Network page reads an empty answer as done
        when:
        def r = script.toolCallDestructiveOps([target: 'network', action: 'disconnect_wifi', confirm: true])
        then:
        r.success == true
        r.target == 'network'
        r.action == 'disconnect_wifi'
        r.warning == 'The hub stays reachable over Ethernet at 192.168.1.20.'
        hubGet.calls*.path == ['/hub2/networkConfiguration', '/hub/advanced/disconnectWiFi']
    }

    def "hub_call_destructive_ops network disconnect_wifi on a Wi-Fi-only hub warns it may be unreachable"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { p -> '{"hasEthernet":false,"lanAddr":null,"hasWiFi":true,"wlanAddr":"192.168.1.21"}' }
        hubGet.register('/hub/advanced/disconnectWiFi') { p -> '' }
        when:
        def r = script.toolCallDestructiveOps([target: 'network', action: 'disconnect_wifi', confirm: true])
        then:
        r.success == true
        r.warning == 'The hub has no Ethernet link and may be unreachable until Wi-Fi is joined again.'
        hubGet.calls*.path == ['/hub2/networkConfiguration', '/hub/advanced/disconnectWiFi']
    }

    def "hub_call_destructive_ops network disconnect_ethernet hits /hub/advanced/disconnectEthernet"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { p -> NET_BOTH }
        hubGet.register('/hub/advanced/disconnectEthernet') { p -> '' }
        when:
        def r = script.toolCallDestructiveOps([target: 'network', action: 'disconnect_ethernet', confirm: true])
        then:
        r.success == true
        r.target == 'network'
        r.warning == 'The hub stays reachable over Wi-Fi at 192.168.1.21.'
        hubGet.calls*.path == ['/hub2/networkConfiguration', '/hub/advanced/disconnectEthernet']
    }

    def "hub_call_destructive_ops cloud disable hits /hub/advanced/disableCloudController and warns about cloud features"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/disableCloudController') { p -> 'disabled' }
        hubGet.register('/hub2/hubData') { p -> '{"disableCloudController":true}' }
        when:
        def r = script.toolCallDestructiveOps([target: 'cloud', action: 'disable', confirm: true])
        then:
        r.success == true
        r.target == 'cloud'
        r.action == 'disable'
        r.cloudDisabled == true
        hubGet.calls*.path == ['/hub/advanced/disableCloudController', '/hub2/hubData']
        r.warning?.toLowerCase()?.contains('alexa')
    }

    def "hub_call_destructive_ops cloud enable hits /hub/advanced/enableCloudController"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/enableCloudController') { p -> 'enabled' }
        hubGet.register('/hub2/hubData') { p -> '{"disableCloudController":false}' }
        when:
        def r = script.toolCallDestructiveOps([target: 'cloud', action: 'enable', confirm: true])
        then:
        r.success == true
        r.target == 'cloud'
        r.action == 'enable'
        r.cloudDisabled == false
        hubGet.calls.any { it.path == '/hub/advanced/enableCloudController' }
    }

    def "hub_call_destructive_ops network/cloud are confirm-gated (throw before any hub call)"() {
        when: script.toolCallDestructiveOps([target: 'network', action: 'disconnect_wifi'])
        then:
        def e1 = thrown(IllegalArgumentException)
        e1.message.contains('SAFETY CHECK FAILED')

        when: script.toolCallDestructiveOps([target: 'cloud', action: 'disable'])
        then:
        def e2 = thrown(IllegalArgumentException)
        e2.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_call_destructive_ops rejects an unknown action for network/cloud targets"() {
        given: enableWrite()
        when: script.toolCallDestructiveOps([target: 'network', action: 'bogus', confirm: true])
        then:
        def e1 = thrown(IllegalArgumentException)
        e1.message == "Unknown action 'bogus' for target 'network'. Valid: disconnect_wifi, disconnect_ethernet."

        when: script.toolCallDestructiveOps([target: 'cloud', action: 'bogus', confirm: true])
        then:
        def e2 = thrown(IllegalArgumentException)
        e2.message == "Unknown action 'bogus' for target 'cloud'. Valid: disable, enable."
        hubGet.calls.isEmpty()
    }

    def "dispatch: hub_call_destructive_ops cloud disable routes through executeTool"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/disableCloudController') { p -> 'disabled' }
        hubGet.register('/hub2/hubData') { p -> '{"disableCloudController":true}' }
        when:
        def r = script.executeTool('hub_call_destructive_ops', [target: 'cloud', action: 'disable', confirm: true])
        then:
        r.success == true
        r.action == 'disable'
    }

    // ---- Per-action arguments: refused before the confirm check and before any hub call ----

    @spock.lang.Unroll
    def "hub_call_destructive_ops refuses #label before the confirm check or any hub call"() {
        given:
        def posted = stubThreadPost([success: true])

        when: 'no confirm: an argument error must still come first'
        script.toolCallDestructiveOps(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == expected
        posted.isEmpty()
        hubGet.calls.isEmpty()

        where:
        label                              | args                                                                              | expected
        'a missing target'                 | [action: 'reset']                                                                 | 'target is required. Valid: zwave, zigbee, matter, thread, network, cloud.'
        'an unknown target'                | [target: 'wifi', action: 'reset']                                                 | "Unknown target 'wifi'. Valid: zwave, zigbee, matter, thread, network, cloud."
        'a missing action'                 | [target: 'matter']                                                                | "action is required for target 'matter'. Valid: reset."
        'fileName with the cloud'          | [target: 'cloud', action: 'disable', fileName: 'fw.bin']                          | "fileName does not apply to target 'cloud' action 'disable'. Nothing was changed. Valid: target, action, confirm."
        'batch with a reset'               | [target: 'zwave', action: 'reset', batch: [nodeIds: [5]]]                         | "batch does not apply to target 'zwave' action 'reset'. Nothing was changed. Valid: target, action, confirm."
        'two keys, named in order'         | [target: 'zigbee', action: 'zigbee_firmware', nodeId: 4, importId: 'i']          | "importId, nodeId do not apply to target 'zigbee' action 'zigbee_firmware'. Nothing was changed. Valid: target, action, confirm."
        'targetIndex with a service flash' | [target: 'zwave', action: 'device_firmware_start_available', nodeId: 4, updateId: 'u', targetIndex: 1] | "targetIndex does not apply to target 'zwave' action 'device_firmware_start_available'. Nothing was changed. Valid: target, action, confirm, nodeId, updateId."
        'a typo before a missing field'    | [target: 'zwave', action: 'device_firmware_start', nodeid: 4]                     | "nodeid does not apply to target 'zwave' action 'device_firmware_start'. Nothing was changed. Valid: target, action, confirm, nodeId, fileName, targetIndex."
        'an unknown batch key'             | [target: 'zwave', action: 'device_firmware_batch_start_available', nodeId: 4, updateId: 'u', batch: [nodeIds: [5], timeout: 60]] | 'Unknown batch field(s): timeout. Valid: nodeIds, inactivityTimeoutSeconds.'
        'a missing batch'                  | [target: 'zwave', action: 'device_firmware_batch_start', nodeId: 4, fileName: 'f']  | "zwave device_firmware_batch_start requires batch.nodeIds. Nothing was changed. See hub_get_tool_guide(section='hub_admin_write_destructive')."
        'a missing nodeId on abort'        | [target: 'zwave', action: 'device_firmware_abort']                                | "zwave device_firmware_abort requires nodeId. Nothing was changed. See hub_get_tool_guide(section='hub_admin_write_destructive')."
        'a blank importId'                 | [target: 'zwave', action: 'local_backup_restore', importId: ' ']                  | "zwave local_backup_restore requires importId. Nothing was changed. See hub_get_tool_guide(section='hub_admin_write_destructive')."
        'a node that is not a number'      | [target: 'zwave', action: 'device_firmware_abort', nodeId: 'kitchen']             | "nodeId must be a decimal Z-Wave node number, got 'kitchen'."
        'a node number that overflows'     | [target: 'zwave', action: 'device_firmware_abort', nodeId: '99999999999']         | "nodeId must be a decimal Z-Wave node number, got '99999999999'."
        'a fileName that is a list'        | [target: 'zwave', action: 'device_firmware_start', nodeId: 4, fileName: ['fw.bin']] | 'fileName must be text (a file name from hub_get_radio_details(includeFirmware=true)), got: [fw.bin]. Nothing was changed.'
        'an updateId that is an object'    | [target: 'zwave', action: 'device_firmware_start_available', nodeId: 4, updateId: [id: 1]] | 'updateId must be text or a number (from hub_get_radio_details(includeFirmware=true, nodeId=N)), got: [id:1]. Nothing was changed.'
    }

    def "hub_call_destructive_ops accepts the guide key beside an action's own arguments"() {
        given:
        enableWrite()
        hubGet.register('/hub/matterDetails/json') { p -> '{"enabled":true}' }
        hubGet.register('/hub/matter/reset') { p -> '{"success":true}' }

        when:
        def r = script.toolCallDestructiveOps([target: 'matter', action: 'reset', confirm: true, bestPracticeKey: 'k'])

        then:
        r.success == true
        r.message == 'Matter reset accepted by the hub.'
    }

    def "dispatch: an argument that does not apply to the action is refused through #outer (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        Map leafArgs = [target: 'cloud', action: 'disable', confirm: false, nodeId: 4]

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_destructive_ops', [tool: 'hub_call_destructive_ops', args: leafArgs]) :
            mcpDriver.callTool('hub_call_destructive_ops', leafArgs)
        def inner = mcpDriver.parseInner(response)

        then:
        response.result.isError == true
        inner.error.startsWith("nodeId does not apply to target 'cloud' action 'disable'.")
        hubGet.calls.isEmpty()

        where:
        outer                        | useGateways
        'hub_manage_destructive_ops' | true
        'the flat tool'              | false
    }

    // ---- Each reply is read the way the hub's own page reads it ----

    @spock.lang.Unroll
    def "hub_call_destructive_ops #target reset with #label is success:#ok"() {
        given:
        enableWrite()
        hubGet.register("/hub/${target}Details/json".toString()) { p -> '{"enabled":true}' }
        hubGet.register(path) { p -> reply }

        when:
        def r = script.toolCallDestructiveOps([target: target, action: 'reset', confirm: true])

        then:
        r.success == ok
        r.outcome == outcome
        ok || r.error == error
        outcome == null || r.note.startsWith("The outcome is unknown. Read hub_get_radio_details(radio='${target}') before repeating it.")
        !r.toString().contains('Internal error')

        where: 'only true (Z-Wave) or {"success":true} counts as done, the answers captured on 2.5.3.161'
        target   | path                  | label                 | reply                                        | ok    | outcome   | error
        'zwave'  | '/hub/zwave/resetJson' | 'a text answer'      | 'Internal error'                             | false | 'unknown' | "The hub's answer to the zwave reset was not recognised."
        'zwave'  | '/hub/zwave/resetJson' | 'no answer'          | ''                                           | false | 'unknown' | "The hub's answer to the zwave reset was empty."
        'zwave'  | '/hub/zwave/resetJson' | 'a JSON list'        | '[1]'                                        | false | 'unknown' | "The hub's answer to the zwave reset was not recognised."
        'matter' | '/hub/matter/reset'    | 'a JSON refusal'     | '{"success":false,"error":"Matter is off"}' | false | null      | 'The hub reported that the matter reset failed: Matter is off'
        'matter' | '/hub/matter/reset'    | 'a text answer'      | 'Internal error'                             | false | 'unknown' | "The hub's answer to the matter reset was not recognised."
        'zigbee' | '/hub/zigbee/reset'    | 'a text answer'      | 'ok'                                         | false | 'unknown' | "The hub's answer to the zigbee reset was not recognised."
        'zigbee' | '/hub/zigbee/reset'    | 'a JSON refusal'     | '{"success":false,"message":"busy"}'        | false | null      | 'The hub reported that the zigbee reset failed: busy'
    }

    def "device_firmware_abort reads {success} as the Z-Wave page does: #label"() {
        given:
        enableWrite()
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << [path: path, body: new JsonSlurper().parseText(body)]; reply
        }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_abort', nodeId: '12', confirm: true])

        then:
        posts == [[path: '/hub/zwave/deviceFirmware/abort', body: [nodeId: 12]]]
        r.success == ok
        (ok ? r.message : r.error) == text

        where:
        label            | reply                                                   | ok    | text
        'a refusal'      | [success: false, message: 'No update in progress']      | false | 'Abort failed: No update in progress'
        'a success'      | [success: true, progress: [status: 'Aborted']]         | true  | 'Aborted'
        'no status'      | [success: true]                                        | true  | 'Firmware update aborted for node 12.'
    }

    def "zwave_chip_firmware reads the update status the way the Z-Wave page does: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwave/startUpdateHubFirmware') { p -> '' }
        hubGet.register('/hub/zwave/updateHubFirmwareStatus') { p -> JsonOutput.toJson(status) }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'zwave_chip_firmware', confirm: true])

        then: 'status shape {stage, status, message} as the page reads it, not captured live'
        hubGet.calls*.path == ['/hub/zwave/startUpdateHubFirmware', '/hub/zwave/updateHubFirmwareStatus']
        r.success == ok
        r.firmwareStatus == status
        ok ? r.note.contains('hub_reboot') : r.error == 'The hub reported the Z-Wave chip update failed: ERROR: no firmware file'

        where:
        label         | status                                                              | ok
        'an error'    | [stage: 'UPDATING', status: 'ERROR: no firmware file', message: 'x'] | false
        'a reboot'    | [stage: 'REBOOT', status: 'Ready', message: 'Rebooting']            | true
    }

    def "zigbee_firmware is refused without a write when #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson(details) }

        when:
        def r = script.toolCallDestructiveOps([target: 'zigbee', action: 'zigbee_firmware', confirm: true])

        then:
        r.success == false
        r.error == "Not started: ${why}. Nothing was changed."
        hubGet.calls*.path == ['/hub/zigbeeDetails/json']

        where:
        label                     | details                                                                  | why
        'Zigbee is disabled'      | [enabled: false, firmwareUpdateAvailable: true]                          | 'Zigbee is disabled'
        'no update is offered'    | [enabled: true, firmwareUpdateAvailable: false]                          | 'the hub offers no Zigbee firmware update'
        'an update is running'    | [enabled: true, firmwareUpdateAvailable: true, firmwareUpdateInProgress: true] | 'a Zigbee firmware update is already running'
    }

    def "zigbee_firmware stops Zigbee, flashes and starts it again, as the Zigbee page does: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zigbeeDetails/json') { p -> '{"enabled":true,"firmwareUpdateAvailable":true,"firmwareUpdateInProgress":false}' }
        hubGet.register('/hub/zigbee/enable/false') { p -> '{"success":true}' }
        hubGet.register('/hub/zigbee/updateFirmware/latest') { p -> flash }
        hubGet.register('/hub/zigbee/enable/true') { p -> restart }

        when:
        def r = script.toolCallDestructiveOps([target: 'zigbee', action: 'zigbee_firmware', confirm: true])

        then:
        hubGet.calls*.path == calls
        r.success == ok
        ok ? r.message == 'Zigbee firmware updated and Zigbee restarted.' : (r.error == error && r.note.contains('hub_set_zigbee(enabled=true)'))

        where:
        label               | flash                                           | restart              | ok    | error
        'all steps succeed' | '{"success":true}'                              | '{"success":true}'   | true  | null
        'the flash fails'   | '{"success":false,"message":"No firmware file"}' | '{"success":true}'  | false | 'The hub did not update the Zigbee firmware: No firmware file'
        'the restart fails' | '{"success":true}'                              | '{"success":false}'  | false | 'The hub did not start Zigbee after the update: no reason given'
        calls = ['/hub/zigbeeDetails/json', '/hub/zigbee/enable/false', '/hub/zigbee/updateFirmware/latest'] + (label == 'the flash fails' ? [] : ['/hub/zigbee/enable/true'])
    }

    def "a network disconnect the Network page would not offer is refused without a write: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { p -> JsonOutput.toJson(net) }

        when:
        def r = script.toolCallDestructiveOps([target: 'network', action: action, confirm: true])

        then:
        r.success == false
        r.error == "Not sent: ${why}. Nothing was changed."
        hubGet.calls*.path == ['/hub2/networkConfiguration']

        where:
        label                       | action                | net                                                                        | why
        'Wi-Fi is not connected'    | 'disconnect_wifi'     | [hasEthernet: true, lanAddr: '192.168.1.20', hasWiFi: true, wlanAddr: null] | 'the hub has no Wi-Fi connection'
        'Ethernet without Wi-Fi'    | 'disconnect_ethernet' | [hasEthernet: true, lanAddr: '192.168.1.20', hasWiFi: false]                | 'Wi-Fi is not connected, so the hub would be unreachable'
        'no Ethernet to shut down'  | 'disconnect_ethernet' | [hasEthernet: false, hasWiFi: true, wlanAddr: '192.168.1.21']               | 'the hub has no Ethernet connection'
    }

    def "a pre-check read that fails says nothing was changed, not that the outcome is unknown: #action"() {
        given:
        enableWrite()
        hubGet.register(path) { p -> throw new RuntimeException('Read timed out') }

        when:
        def r = script.toolCallDestructiveOps([target: target, action: action, confirm: true])

        then:
        r.success == false
        r.error == "${verb}: ${why}. Nothing was changed."
        hubGet.calls*.path == [path]

        where:
        target    | action            | path                         | verb          | why
        'zigbee'  | 'zigbee_firmware' | '/hub/zigbeeDetails/json'    | 'Not started' | 'the Zigbee details could not be read (Read timed out)'
        'matter'  | 'reset'           | '/hub/matterDetails/json'    | 'Not sent'    | 'the Matter details could not be read (Read timed out)'
        'network' | 'disconnect_wifi' | '/hub2/networkConfiguration' | 'Not sent'    | 'the network configuration could not be read (Read timed out)'
    }

    def "a Wi-Fi disconnect that the hub answers with text is its refusal"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { p -> NET_BOTH }
        hubGet.register('/hub/advanced/disconnectWiFi') { p -> 'Failed to disconnect' }

        when:
        def r = script.toolCallDestructiveOps([target: 'network', action: 'disconnect_wifi', confirm: true])

        then: 'the reply text is not captured live; the Network page shows any text as the error'
        r.success == false
        r.error == 'The hub did not disconnect: it answered Failed to disconnect'
    }

    def "a cloud change whose setting does not read back is #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/disableCloudController') { p -> 'disabled' }
        hubGet.register('/hub2/hubData') { p -> hubData }

        when:
        def r = script.toolCallDestructiveOps([target: 'cloud', action: 'disable', confirm: true])

        then:
        r.success == ok
        ok ? r.note == 'The hub accepted the request, but its cloud setting could not be read back.' :
             (r.error == 'The hub accepted the request but the cloud still reads enabled.' && r.cloudDisabled == false)

        where:
        label                        | hubData                             | ok
        'success:false when unchanged' | '{"disableCloudController":false}' | false
        'success with a note when unreadable' | '{"name":"hub"}'            | true
    }

    // requireDestructiveConfirm takes a Boolean: text reached it as a MissingMethodException that the
    // tools' catch blocks reported as a hub failure.
    @spock.lang.Unroll
    def "#tool refuses confirm sent as text ('#confirm') as an argument error, before any hub call"() {
        given:
        enableWrite()
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posts << path; [success: true] }

        when:
        script."${method}"(args + [confirm: confirm])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "confirm must be true or false (got '${confirm}'): send the JSON boolean, not text or a number.".toString()
        hubGet.calls.isEmpty()
        posts.isEmpty()

        where:
        [row, confirm] << [[
            ['hub_call_matter unpair', 'toolCallMatter', [action: 'unpair', deviceId: '5']],
            ['hub_call_zigbee clear_trust_center_keys', 'toolCallZigbee', [action: 'clear_trust_center_keys']],
            ['hub_set_zwave disable', 'toolSetZwave', [enabled: false]],
            ['hub_set_zwave zwaveJs', 'toolSetZwave', [zwaveJs: true]],
            ['hub_set_zigbee disable', 'toolSetZigbee', [enabled: false]],
            ['hub_call_zwave exclusion_start', 'toolCallZwave', [action: 'exclusion_start']],
            ['hub_call_matter thread_disable', 'toolCallMatter', [action: 'thread_disable']],
            ['hub_call_destructive_ops cloud disable', 'toolCallDestructiveOps', [target: 'cloud', action: 'disable']],
            ['hub_call_zwave node_remove', 'toolCallZwave', [action: 'node_remove', nodeId: '5']],
            ['hub_call_zwave link_test_start', 'toolCallZwave', [action: 'link_test_start', nodeId: '5']],
            ['hub_call_zwave cc_command', 'toolCallZwave', [action: 'cc_command', nodeId: '5', cc: [commandClass: 37, methodName: 'get']]],
            ['hub_call_matter disable', 'toolCallMatter', [action: 'disable']],
            ['hub_call_matter reinstall', 'toolCallMatter', [action: 'reinstall']]
        ], ['true', 'false']].combinations()
        tool = row[0]
        method = row[1]
        args = row[2]
    }

    def "zwave_chip_firmware does not claim a start the status does not show: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwave/startUpdateHubFirmware') { p -> '' }
        hubGet.register('/hub/zwave/updateHubFirmwareStatus') { p -> if (status == null) throw new RuntimeException('Read timed out'); JsonOutput.toJson(status) }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'zwave_chip_firmware', confirm: true])

        then:
        r.success == ok
        (ok ? r.message : r.error) == text
        ok || (r.outcome == 'unknown' && r.note.startsWith('Poll hub_get_radio_details(includeStatus=true) status.zwaveChipFirmware before repeating it.'))

        where:
        label               | status                            | ok    | text
        'an unreadable status' | null                           | false | 'The start was sent but the update status could not be read, so the outcome is unknown.'
        'stage IDLE'        | [stage: 'IDLE', status: '']       | true  | 'Start sent; the hub shows no update running yet (stage IDLE). Poll hub_get_radio_details(includeStatus=true) status.zwaveChipFirmware.'
        'an update running' | [stage: 'UPDATING', status: '40%'] | true | 'Z-Wave chip (hub radio) firmware update started.'
    }

    def "zigbee_firmware tells the caller Zigbee may be stopped when a step fails: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zigbeeDetails/json') { p -> '{"enabled":true,"firmwareUpdateAvailable":true,"firmwareUpdateInProgress":false}' }
        hubGet.register('/hub/zigbee/enable/false') { p -> stop.call() }
        hubGet.register('/hub/zigbee/updateFirmware/latest') { p -> flash.call() }
        hubGet.register('/hub/zigbee/enable/true') { p -> '{"success":true}' }

        when:
        def r = script.toolCallDestructiveOps([target: 'zigbee', action: 'zigbee_firmware', confirm: true])

        then:
        r.success == false
        r.error == error
        r.note.contains(note)
        hubGet.calls*.path.contains('/hub/zigbee/updateFirmware/latest') == flashed

        where:
        label                 | stop                                     | flash                                           | flashed | error                                                              | note
        'the stop times out'  | { throw new RuntimeException('Read timed out') } | { '{"success":true}' }                 | false   | 'zigbee zigbee_firmware failed: Read timed out'                    | 'Zigbee may be stopped. Turn it back on with hub_set_zigbee(enabled=true)'
        'the stop is refused' | { '{"success":false,"message":"busy"}' } | { '{"success":true}' }                          | false   | 'The hub did not stop Zigbee for the update: busy'                 | 'Nothing was flashed.'
        'the flash throws'    | { '{"success":true}' }                   | { throw new RuntimeException('Read timed out') } | true   | 'zigbee zigbee_firmware failed: Read timed out'                    | 'The outcome is unknown'
    }

    def "zigbee_firmware whose flash throws still says how to restart Zigbee"() {
        given:
        enableWrite()
        hubGet.register('/hub/zigbeeDetails/json') { p -> '{"enabled":true,"firmwareUpdateAvailable":true,"firmwareUpdateInProgress":false}' }
        hubGet.register('/hub/zigbee/enable/false') { p -> '{"success":true}' }
        hubGet.register('/hub/zigbee/updateFirmware/latest') { p -> throw new RuntimeException('Read timed out') }

        when:
        def r = script.toolCallDestructiveOps([target: 'zigbee', action: 'zigbee_firmware', confirm: true])

        then:
        r.note.contains('Zigbee was stopped for the update. Turn it back on with hub_set_zigbee(enabled=true)')
        !hubGet.calls.any { it.path == '/hub/zigbee/enable/true' }
    }

    // A page is passed on as the hub's text, with no web-page detection.
    def "a destructive refusal answered with a web page is success:false with the hub's text: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwave/resetJson') { p -> '<html><body>Login</body></html>' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            [_unparseable: true, message: 'hub returned a non-JSON body from /hub/zwave/deviceFirmware/abort: <html><body>Login</body></html>']
        }

        when:
        def r = script.toolCallDestructiveOps(args + [confirm: true])

        then:
        r.success == false
        r.error.startsWith(error)
        r.response == response

        where:
        label            | args                                                          | error                                                     | response
        'a GET reset'    | [target: 'zwave', action: 'reset']                            | "The hub's answer to the zwave reset was not recognised." | null
        'a POST abort'   | [target: 'zwave', action: 'device_firmware_abort', nodeId: '5'] | 'Abort failed: hub returned a non-JSON body'           | [_unparseable: true, message: 'hub returned a non-JSON body from /hub/zwave/deviceFirmware/abort: <html><body>Login</body></html>']
    }

    def "hub_call_zwave node_ping refuses a nodeId that is not a decimal node number before any hub call: #nodeId"() {
        when:
        script.toolCallZwave([action: 'node_ping', nodeId: nodeId])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "nodeId must be a decimal Z-Wave node number, got '${nodeId}'.".toString()
        hubGet.calls.isEmpty()

        where:
        nodeId << ['0x0A', 'seven', '99999999999']
    }

    def "dispatch: hub_call_matter pair routes through executeTool and commissions by setup code"() {
        given:
        settingsMap.enableWrite = true
        // Firmware 2.5.2 pairs with POST /hub/matter/pairWithNetworkCredentials (issue #490).
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: '', hasStoredPassword: false]) }
        def posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posted.path = path; posted.body = new JsonSlurper().parseText(body); [nodeId: 9, error: '']
        }
        when:
        def r = script.executeTool('hub_call_matter', [action: 'pair', setupCode: '12345678901'])
        then:
        r.success == true
        r.action == 'pair'
        r.nodeId == '9'
        posted.path == '/hub/matter/pairWithNetworkCredentials'
        posted.body.setupCode == '12345678901'
        !hubGet.calls.any { it.path == '/hub/matter/pair' }
    }

    // ---- Silent-failure fix: a hub fault on a write surfaces as success:false ----

    def "a hub fault on a write GET returns success:false, not a fabricated success"() {
        given:
        // No handler registered for /hub/zwave/enable/true -> hubInternalGet throws ->
        // throwing _radioGet propagates -> the tool's catch reports success:false.
        when:
        def r = script.toolSetZwave([enabled: true])

        then:
        r.success == false
        r.error
    }

    @spock.lang.Unroll
    def "a Z-Wave #verb whose answer times out reports the radio's state read back: #label"() {
        given:
        enableWrite()
        hubGet.register("/hub/zwave/enable/${on}".toString()) { p -> throw new RuntimeException('Read timed out') }
        hubGet.register('/hub/zwaveDetails/json') { p -> if (details == null) throw new RuntimeException('Connection reset'); JsonOutput.toJson(details) }
        List warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null ->
            if (level == 'warn') warnings << message
        }

        when:
        def r = script.toolSetZwave([enabled: on, confirm: true])

        then:
        hubGet.calls*.path == ["/hub/zwave/enable/${on}".toString(), '/hub/zwaveDetails/json']
        warnings.any { it.contains('Read timed out') }
        r.success == landed
        landed ? (r.enabled == on && r.note.contains(note)) :
            (r.outcome == 'unknown' && r.error == "The Z-Wave ${verb} got no answer in time, and the radio does not read ${on ? 'enabled' : 'disabled'} yet.".toString() &&
             r.note == "The outcome is unknown: the radio may still be changing. Read hub_get_radio_details(radio='zwave') before repeating it.")

        where:
        label                  | on    | details                          | landed | note
        'Z-Wave JS starting'   | true  | [enabled: true, zwaveJS: true]   | true   | 'zwaveJSReady'
        'legacy stack'         | true  | [enabled: true, zwaveJS: false]  | true   | 'the radio may still be starting'
        'disabled'             | false | [enabled: false, zwaveJS: true]  | true   | 'the radio reads disabled'
        'not landed yet'       | true  | [enabled: false]                 | false  | null
        'read-back fails'      | true  | null                             | false  | null
        verb = on ? 'enable' : 'disable'
    }

    def "a Z-Wave enable that fails without timing out is a failure without a state read"() {
        given:
        hubGet.register('/hub/zwave/enable/true') { p -> throw new RuntimeException('Connection refused') }
        hubGet.register('/hub/zwaveDetails/json') { p -> '{"enabled":true}' }

        when:
        def r = script.toolSetZwave([enabled: true])

        then:
        r.success == false
        r.error == 'Z-Wave enable/disable failed: Connection refused'
        r.note == "Read hub_get_radio_details(radio='zwave') before repeating it."
        !hubGet.calls.any { it.path == '/hub/zwaveDetails/json' }
    }

    def "a Z-Wave long-range channel change whose current settings are not an object is refused without an update"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> 'Z-Wave is starting' }

        when:
        def r = script.toolSetZwave([longRangeChannel: 0])

        then:
        r.success == false
        r.error == 'Could not read the current Z-Wave settings to keep them; nothing was sent.'
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
    }

    def "a Z-Wave enable the hub refuses with an HTTP status is a failure without a state read"() {
        given:
        hubGet.register('/hub/zwave/enable/true') { p -> throw new FakeHttpException(500, 'Read timed out') }
        hubGet.register('/hub/zwaveDetails/json') { p -> '{"enabled":true}' }

        when:
        def r = script.toolSetZwave([enabled: true])

        then: 'a status means the hub answered, even when the message reads like a timeout'
        r.success == false
        r.error == 'Z-Wave enable/disable failed: HTTP 500: Read timed out'
        !hubGet.calls.any { it.path == '/hub/zwaveDetails/json' }
    }

    def "a hub fault on a destructive reset returns success:false (no fabricated 'unpaired')"() {
        given:
        enableWrite()
        // A hub whose Z-Wave radio is turned off answers the reset with HTTP 500.
        hubGet.register('/hub/zwave/resetJson') { p -> throw new FakeHttpException(500) }
        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'reset', confirm: true])

        then:
        r.success == false
        r.error.contains('HTTP 500')
        r.note.startsWith('The outcome is unknown: read the state (hub_get_radio_details')
    }

    // ---- POST-path verification (verb + path + body shape) ----

    def "hub_call_zwave node_refresh POSTs form-encoded zwaveNodeId"() {
        given:
        zwaveNodes(false, [7])
        def posted = [:]
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean retry = false ->
            posted.path = path; posted.body = body; [data: 'ok']
        }

        when:
        def res = script.toolCallZwave([action: 'node_refresh', nodeId: '7'])

        then:
        posted.path == '/hub/zwave/refreshNodeStatus'
        posted.body == [zwaveNodeId: '7']
        res.success == true
    }

    def "hub_call_zwave grant_keys POSTs JSON to /hub/zwave/securityKeys"() {
        given:
        def posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean retry = false ->
            posted.path = path; posted.body = body; [success: true]
        }

        when:
        def res = script.toolCallZwave([action: 'grant_keys', securityKeys: [S2Authenticated: true]])

        then:
        posted.path == '/hub/zwave/securityKeys'
        new JsonSlurper().parseText(posted.body) == [accept: true, S2Authenticated: true]
        res.success == true
    }

    def "hub_call_zwave node_replace POSTs JSON to /hub2/zwave/nodeReplace"() {
        given:
        zwaveNodes(false, [9])
        def posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean retry = false ->
            posted.path = path; posted.body = body; [success: true]
        }

        when:
        def res = script.toolCallZwave([action: 'node_replace', nodeId: '9'])

        then:
        posted.path == '/hub2/zwave/nodeReplace'
        posted.body.contains('zwaveNodeId')
        posted.body.contains('9')
        res.success == true
    }

    // The SmartStart page counts only status "success" as saved.
    def "hub_call_zwave smartstart_delete POSTs nodeDSK and succeeds only on status success: #label"() {
        given:
        def posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean retry = false ->
            posted.path = path; posted.body = new JsonSlurper().parseText(body); reply
        }

        when:
        def res = script.toolCallZwave([action: 'smartstart_delete', nodeDsk: 'ABCD-1234'])

        then:
        posted == [path: '/mobileapi/zwave/smartstart/delete', body: [nodeDSK: 'ABCD-1234']]
        res.success == ok
        ok ? res.message == 'SmartStart entry deleted.' : res.error.startsWith('The hub did not save the SmartStart change')

        where:
        label         | reply                                   | ok
        'success'     | [status: 'success']                     | true
        'failed'      | [status: 'failed', message: 'unknown']  | false
        'success:true'| [success: true]                         | false
        'no answer'   | null                                    | false
    }

    def "hub_call_destructive_ops device_firmware_start POSTs fileName to the firmware endpoint"() {
        given:
        enableWrite()
        def posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean retry = false ->
            posted.path = path; posted.body = body; [success: true]
        }

        when:
        def res = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_start', nodeId: '5', fileName: 'fw.gbl', confirm: true])

        then:
        posted.path == '/hub/zwave/deviceFirmware/start'
        posted.body.contains('fileName')
        posted.body.contains('fw.gbl')
        res.success == true
    }

    def "hub_call_destructive_ops device_firmware_start passes targetIndex to startBody.target (decoupled from the target selector)"() {
        given:
        enableWrite()
        def posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean retry = false ->
            posted.path = path; posted.body = new JsonSlurper().parseText(body); [success: true]
        }

        when:
        // `target` here is the radio selector (zwave); targetIndex=7 is the FIRMWARE index, which must
        // reach startBody.target — proving the renamed firmware-index arg is decoupled from the selector.
        def res = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_start',
            nodeId: '5', fileName: 'fw.gbl', targetIndex: 7, confirm: true])

        then:
        posted.path == '/hub/zwave/deviceFirmware/start'
        posted.body.target == 7        // the firmware target index, NOT the radio selector
        posted.body.nodeId == 5         // a number, as the hub's Z-Wave page sends it
        posted.body.fileName == 'fw.gbl'
        res.success == true
    }

    // ---- repair_start: modern endpoint + legacy fallback ----

    def "repair_start hits zwaveRepair2 and points to its status for progress"() {
        given:
        hubGet.register('/hub/zwaveRepair2?resetStats=false&maxHealth=10') { p -> 'started' }

        when:
        def res = script.toolCallZwave([action: 'repair_start'])

        then:
        res.success == true
        !res.containsKey('duration')
        res.note.contains('status.zwaveRepair')
        hubGet.calls*.path == ['/hub/zwaveRepair2']
    }

    def "repair_start does NOT report success when the ?-in-path guard fires"() {
        // The guard is a server coding bug, not a hub fault, so _radioGetSafe rethrows it instead
        // of turning it into the {error} map that triggers the legacy fallback. Without that
        // rethrow, a conversion regressed to an embedded querystring would 404, silently fall
        // through to /hub/zwaveRepair, and report success -- the exact silent-success shape the
        // guard exists to end.
        given: 'the modern endpoint raises the guard the way _hubRequest would'
        hubGet.register('/hub/zwaveRepair2') { p ->
            throw new IllegalStateException(
                "hubInternal* path must not contain a querystring: '/hub/zwaveRepair2?resetStats=false' -- pass the query map instead")
        }
        and: 'the legacy endpoint WOULD succeed, so a laundered guard would look like success'
        boolean legacyTried = false
        hubGet.register('/hub/zwaveRepair') { p -> legacyTried = true; 'legacy started' }

        when:
        def res = script.toolCallZwave([action: 'repair_start'])

        then: 'the tool reports failure and never reaches the fallback'
        res.success == false
        res.error?.contains('querystring')
        !legacyTried
    }

    def "repair_start that zwaveRepair2 fails is a failure, with no legacy fallback"() {
        given:
        hubGet.register('/hub/zwaveRepair2') { p -> throw new FakeHttpException(500) }
        hubGet.register('/hub/zwaveRepair') { p -> 'legacy started' }

        when:
        def res = script.toolCallZwave([action: 'repair_start'])

        then:
        res.success == false
        hubGet.calls*.path == ['/hub/zwaveRepair2']
    }

    // ---- query-map conversions: composed-key pins ----
    //
    // These six endpoints had NO coverage of any kind, so a mistyped query KEY (zwaveNodeId vs
    // nodeId, setupCode vs code) would have shipped silently -- the hub would 400/ignore it and the
    // tool would still report success. The mock recomposes 'path?k=v' from the query map, so
    // asserting calls[].key pins both the path AND the parameter names.

    def "getNodeState passes the node id as a query map"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/zwave2/getNodeState') { p -> 'IDLE' }

        when:
        script.toolGetRadioDetails([radio: 'zwave', nodeId: '7'])

        then:
        hubGet.calls*.key.contains('/hub/zwave2/getNodeState?node=7')
    }

    def "the SmartStart list cache-busts with a t query param"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/mobileapi/zwave/smartstart/list') { p -> JsonOutput.toJson([]) }

        when:
        script.toolGetRadioDetails([radio: 'zwave', includeSmartStart: true])

        then: 'the key carries a t= param (its value is now(), fixed by the harness)'
        hubGet.calls*.key.any { it.startsWith('/mobileapi/zwave/smartstart/list?t=') }
    }

    def "updateChannelAndPower passes channel + powerLevel as a query map"() {
        given:
        enableWrite()
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channels: [20], powerLevels: [8]]) }
        hubGet.register('/hub/zigbee/updateChannelAndPower') { p -> 'ok' }

        when:
        def res = script.toolSetZigbee([channel: 20, powerLevel: 8, confirm: true])

        then:
        res.success == true
        hubGet.calls*.key.contains('/hub/zigbee/updateChannelAndPower?channel=20&powerLevel=8')
    }

    def "repair_node passes zwaveNodeId as a query map"() {
        given:
        enableWrite()
        zwaveNodes(false, [12])
        hubGet.register('/hub/zwaveNodeRepair2') { p -> 'started' }

        when:
        def res = script.toolCallZwave([action: 'repair_node', nodeId: '12'])

        then:
        res.success == true
        hubGet.calls*.key.contains('/hub/zwaveNodeRepair2?zwaveNodeId=12')
    }

    def "antenna_test_start passes node as a query map"() {
        given:
        enableWrite()
        zwaveNodes(true, [9])
        hubGet.register('/hub/zwave2/startAntennaTest') { p -> 'started' }

        when:
        def res = script.toolCallZwave([action: 'antenna_test_start', nodeId: '9'])

        then:
        res.success == true
        hubGet.calls*.key.contains('/hub/zwave2/startAntennaTest?node=9')
    }

    def "matter openPairingWindow passes node as a query map"() {
        given:
        enableWrite()
        hubGet.register('/hub/matter/openPairingWindow') { p -> JsonOutput.toJson([success: true]) }

        when:
        def res = script.toolCallMatter([action: 'open_pairing_window', nodeId: '3001'])

        then:
        res.success == true
        hubGet.calls*.key.contains('/hub/matter/openPairingWindow?node=3001')
    }

    // ---- include* read folds ----

    def "includeStatus attaches the zwave/zigbee pollers and omits the dropped matter slot"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/zwaveRepair2Status') { p -> JsonOutput.toJson([stage: 'IDLE']) }
        hubGet.register('/hub/checkZwaveRepairRunning') { p -> JsonOutput.toJson([isZWaveNetworkHealRunning: 'false']) }
        hubGet.register('/hub/getZwaveExcludeModeStatus') { p -> '{"excluding":false,"elapsed":0}' }
        hubGet.register('/hub/zigbeeInfo/status') { p -> JsonOutput.toJson([networkState: 'ONLINE']) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then:
        r.status?.containsKey('zwaveRepair')
        r.status?.containsKey('zigbee')
        !r.status?.containsKey('matter')
    }

    def "a failing include surfaces an {error} under its key without failing the whole read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        // matterLogs NOT registered -> _radioGetSafe returns {error}; the read still succeeds.

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeLogs: true])

        then:
        r instanceof Map          // the base read came back, did not throw
        r.matterLogs?.error       // the failed include is visible, not thrown
    }


    // ---- remaining GET smokes + confirm-gate + unknown-action default ----

    def "hub_set_zigbee disable is confirm-gated"() {
        when: script.toolSetZigbee([enabled: false])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_set_zigbee enabled=true enables the radio without confirm"() {
        given:
        hubGet.register('/hub/zigbee/enable/true') { p -> 'ok' }

        when:
        def r = script.toolSetZigbee([enabled: true])

        then:
        r.success == true
        r.enabled == true
        hubGet.calls*.path == ['/hub/zigbee/enable/true']
    }

    def "hub_set_#radio enabled=false with confirm and a fresh backup disables the radio"() {
        given:
        enableWrite()
        hubGet.register("/hub/${radio}/enable/false".toString()) { p -> 'ok' }

        when:
        def r = script."toolSet${radio.capitalize()}"([enabled: false, confirm: true])

        then:
        r.success == true
        r.enabled == false
        hubGet.calls*.path == ["/hub/${radio}/enable/false".toString()]

        where:
        radio << ['zigbee', 'zwave']
    }


    // Live (software hub): the reboot answers the plain text "done", as rebuild_network does.
    def "hub_call_zigbee radio_reboot succeeds only on the hub's done: #label"() {
        given:
        zigbeeDetails()
        hubGet.register('/hub/rebootZigbeeRadio') { p -> reply }

        when:
        def r = script.toolCallZigbee([action: 'radio_reboot'])

        then:
        hubGet.calls*.key == ['/hub/zigbeeDetails/json', '/hub/rebootZigbeeRadio']
        r.success == ok
        ok ? r.message == 'Zigbee radio reboot requested.' : r.error == "The hub did not reboot the Zigbee radio: ${reason}".toString()

        where:
        label          | reply                                       | ok    | reason
        'done'         | 'done'                                      | true  | null
        'other text'   | 'cannot reboot radio'                       | false | 'cannot reboot radio'
        'a refusal'    | '{"success":false,"message":"radio busy"}'  | false | 'radio busy'
        'a JSON yes'   | '{"success":true}'                          | false | 'no reason given'
    }

    def "hub_call_zigbee's schema no longer offers channel_scan"() {
        when:
        def action = script.getAllToolDefinitions().find { it.name == 'hub_call_zigbee' }.inputSchema.properties.action

        then:
        action.enum == ['radio_reboot', 'rebuild_network', 'clear_trust_center_keys', 'pairing_start', 'pairing_status', 'pairing_stop']
        !action.description.contains('channel_scan')
    }

    def "hub_call_zigbee refuses a channel_scan action before any hub call"() {
        when:
        script.toolCallZigbee([action: 'channel_scan'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "Unknown action 'channel_scan'. Valid: radio_reboot, rebuild_network, clear_trust_center_keys, pairing_start, pairing_status, pairing_stop. For a channel scan use hub_get_radio_details(includeChannelScan=true)."
        hubGet.calls.isEmpty()
    }

    def "dispatch: hub_call_zigbee channel_scan is refused without a hub call"() {
        given:
        settingsMap.enableWrite = true

        when:
        def response = mcpDriver.callTool('hub_call_zigbee', [action: 'channel_scan'])

        then:
        response.result.isError == true
        def error = mcpDriver.parseInner(response).error
        error.contains('Unknown action \'channel_scan\'')
        error.contains('hub_get_radio_details(includeChannelScan=true)')
        hubGet.calls.isEmpty()
    }

    def "hub_call_zigbee without an action points a scan caller at hub_get_radio_details"() {
        when: script.toolCallZigbee([:])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == 'action is required. Valid: radio_reboot, rebuild_network, clear_trust_center_keys, pairing_start, pairing_status, pairing_stop. For a channel scan use hub_get_radio_details(includeChannelScan=true).'
        hubGet.calls.isEmpty()
    }

    // ---- hub_call_zigbee clear_trust_center_keys ----

    def "hub_call_zigbee clear_trust_center_keys is refused without confirm before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolCallZigbee([action: 'clear_trust_center_keys'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('SAFETY CHECK FAILED')
        hubGet.calls.isEmpty()
    }

    def "hub_call_zigbee clear_trust_center_keys without a recent backup is refused before the clear"() {
        given:
        settingsMap.enableWrite = true
        hubGet.register('/hub2/localBackups') { p -> '[]' }

        when:
        script.toolCallZigbee([action: 'clear_trust_center_keys', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('BACKUP REQUIRED')
        !hubGet.calls.any { it.path == '/hub/clearZigbeeTrustCenterKeys' }
    }

    def "hub_call_zigbee clear_trust_center_keys with confirm sends one GET and passes the reply through"() {
        given:
        enableWrite()
        zigbeeDetails()
        hubGet.register('/hub/clearZigbeeTrustCenterKeys') { p -> 'done' }

        when:
        def r = script.toolCallZigbee([action: 'clear_trust_center_keys', confirm: true])

        then:
        hubGet.calls*.key == ['/hub/zigbeeDetails/json', '/hub/clearZigbeeTrustCenterKeys']
        r.success == true
        r.action == 'clear_trust_center_keys'
        r.response == 'done'
        r.warning.contains("hub_get_radio_details(radio='zigbee') zigbeeData.devices")
    }

    def "hub_call_zigbee clear_trust_center_keys with a reply other than done is success:false: #label"() {
        given:
        enableWrite()
        zigbeeDetails()
        hubGet.register('/hub/clearZigbeeTrustCenterKeys') { p -> reply }

        when:
        def r = script.toolCallZigbee([action: 'clear_trust_center_keys', confirm: true])

        then:
        r.success == false
        r.error.startsWith('The hub did not confirm the trust center key clear: ')
        r.note.contains("hub_get_radio_details(radio='zigbee')")
        r.response == expected

        where:
        label        | reply                    | expected
        'empty body' | ''                       | null
        'a page'     | '<html>Login</html>'     | '<html>Login</html>'
        'JSON'       | '{"success":false}'      | [success: false]
    }

    def "hub_call_zigbee clear_trust_center_keys accepts done with surrounding whitespace"() {
        given:
        enableWrite()
        zigbeeDetails()
        hubGet.register('/hub/clearZigbeeTrustCenterKeys') { p -> 'done\n' }

        expect:
        script.toolCallZigbee([action: 'clear_trust_center_keys', confirm: true]).success == true
    }

    def "hub_call_zigbee clear_trust_center_keys reports a hub failure as success:false"() {
        given:
        enableWrite()
        zigbeeDetails()
        hubGet.register('/hub/clearZigbeeTrustCenterKeys') { p -> throw new RuntimeException('HTTP 500') }

        when:
        def r = script.toolCallZigbee([action: 'clear_trust_center_keys', confirm: true])

        then:
        r.success == false
        r.action == 'clear_trust_center_keys'
        r.error == "Zigbee action 'clear_trust_center_keys' failed: HTTP 500"
        hubGet.calls*.path == ['/hub/zigbeeDetails/json', '/hub/clearZigbeeTrustCenterKeys']
    }

    @spock.lang.Unroll
    def "dispatch: hub_call_zigbee clear_trust_center_keys #label (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        zigbeeDetails()
        hubGet.register('/hub/clearZigbeeTrustCenterKeys') { p -> 'done' }
        Map leafArgs = [action: 'clear_trust_center_keys'] + (confirm ? [confirm: true] : [:])

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_radio', [tool: 'hub_call_zigbee', args: leafArgs]) :
            mcpDriver.callTool('hub_call_zigbee', leafArgs)
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        (response.result.isError == true) == !confirm
        confirm ? inner.success == true : inner.error.startsWith('SAFETY CHECK FAILED')
        hubGet.calls*.path == (confirm ? ['/hub/zigbeeDetails/json', '/hub/clearZigbeeTrustCenterKeys'] : [])

        where:
        label                    | confirm | useGateways
        'is refused w/o confirm' | false   | true
        'is refused w/o confirm' | false   | false
        'runs with confirm'      | true    | true
        'runs with confirm'      | true    | false
    }

    // ---- hub_get_radio_details radio='thread' ----

    @spock.lang.Unroll
    def "radio='#radio' reads the Thread page once and returns it under threadData"() {
        given:
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS }

        when:
        def r = script.toolGetRadioDetails([radio: radio])

        then:
        hubGet.calls*.key == [THREAD_PATH]
        r.source == 'hub_api'
        r.endpoint == THREAD_PATH
        r.threadData == new JsonSlurper().parseText(THREAD_DETAILS)
        r.threadData.enabled == false
        r.threadData.extraBreadcrumb == 'Thread details'
        !r.containsKey('channelScan')
        !r.containsKey('zigbeeData')
        !r.containsKey('success')
        !script._deviceSnapshotRead('hub_get_radio_details', [radio: radio, includeChannelScan: true])

        where:
        radio << ['thread', 'Thread', 'THREAD']
    }

    def "radio='thread' reports a hub failure as success:false"() {
        given:
        hubGet.register(THREAD_PATH) { p -> throw new RuntimeException('Read timed out') }

        when:
        def r = script.toolGetRadioDetails([radio: 'thread'])

        then:
        r.success == false
        r.endpoint == THREAD_PATH
        r.error == 'Thread query failed: Read timed out'
        r.note.contains('retry')
        !r.containsKey('threadData')
        hubGet.calls*.path == [THREAD_PATH]
    }

    def "radio='thread' with a reply that is not the Thread details is success:false: #label"() {
        given:
        hubGet.register(THREAD_PATH) { p -> if (reply instanceof Exception) throw reply; reply }
        List warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null ->
            if (level == 'warn') warnings << message
        }

        when:
        def r = script.toolGetRadioDetails([radio: 'thread'])

        then:
        r.success == false
        r.error == error
        r.note == 'A hub without a Thread radio still answers this read (enabled:false), so this is a hub fault: retry.'
        !r.containsKey('threadData')
        // One warn line, carrying the start of a non-JSON reply, which the error carries too.
        warnings == ["Thread endpoint ${THREAD_PATH} failed: ${error - 'Thread query failed: '}".toString()]

        where:
        label         | reply                      | error
        'a page'      | '<html>Login</html>'       | 'Thread query failed: the reply was not the Thread details: <html>Login</html>'
        'a JSON list' | '[]'                       | 'Thread query failed: the reply was not the Thread details: []'
        'HTTP 403'    | new FakeHttpException(403) | 'Thread query failed: HTTP 403'
        'HTTP 401'    | new FakeHttpException(401) | 'Thread query failed: HTTP 401'
        'HTTP 500'    | new FakeHttpException(500) | 'Thread query failed: HTTP 500'
        // A status the message does not carry leads the error text.
        'bare 502'    | new FakeHttpException(502, 'Bad Gateway') | 'Thread query failed: HTTP 502: Bad Gateway'
        // A JSON refusal is a failed read too, not the Thread details.
        'a refusal'   | '{"success":false,"error":"Thread service unavailable"}' | 'Thread query failed: Thread service unavailable'
        'an error'    | '{"error":"busy"}'         | 'Thread query failed: busy'
    }

    // borderRouterDataset is the Thread operational dataset, which carries the network key.
    def "radio='thread' masks borderRouterDataset as a credential: #label"() {
        given:
        if (hide != null) settingsMap.redactCredentials = hide
        String json = dataset == null ? 'null' : '"' + dataset + '"'
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS.replace('"borderRouterDataset":null', '"borderRouterDataset":' + json) }

        when:
        def r = script.toolGetRadioDetails([radio: 'thread'])

        then:
        r.threadData.borderRouterDataset == shown
        r.threadData.redacted == (redacted ? true : null)
        redacted == JsonOutput.toJson(r).contains('***redacted (password)***')

        where:
        label            | hide  | dataset            | shown                       | redacted
        'on by default'  | null  | '0E08000000000001' | '***redacted (password)***' | true
        'on'             | true  | '0E08000000000001' | '***redacted (password)***' | true
        'off'            | false | '0E08000000000001' | '0E08000000000001'          | false
        'null stays'     | true  | null               | null                        | false
    }

    def "a Thread write masks the dataset in the reply it returns: #label"() {
        given:
        enableWrite()
        def details = new JsonSlurper().parseText(THREAD_DETAILS) + [borderRouterDataset: '0E08000000000001']
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }
        stubThreadPost(refused ? details + [success: false, error: 'Thread is disabled'] : details)

        when:
        def r = destructive ? script.toolCallDestructiveOps(args + [target: 'thread']) : script.toolCallMatter(args)

        then:
        r.success == !refused
        r.response.borderRouterDataset == '***redacted (password)***'
        r.response.redacted == true
        !JsonOutput.toJson(r).contains('0E08000000000001')

        where:
        label                | destructive | refused | args
        'thread_network_detach' | false       | false   | [action: 'thread_network_detach', confirm: true]
        'thread_network_join' | false       | false   | [action: 'thread_network_join', ipAddress: '192.0.2.7']
        'thread_set_channel' | false       | false   | [action: 'thread_set_channel', channel: 15]
        'a refusal'          | false       | true    | [action: 'thread_set_channel', channel: 15]
        'the Thread reset'   | true        | false   | [action: 'reset', confirm: true]
        'a refused reset'    | true        | true    | [action: 'reset', confirm: true]
    }

    // ---- A {success:false} reply fails the write; text or no reply is the hub's acceptance ----
    // Live (emulated hub): updateChannelAndPower and zwaveDetails/update refuse with a bare {"success":false}.

    def "#label fails on the hub's {success:false} reply"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/device/fullJson/42') { JsonOutput.toJson([device: [id: 42]]) }
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, region: 'US', secureJoin: 1, longRangeChannel: 2]) }
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channels: [20], powerLevels: [8]]) }
        hubGet.register(path) { p -> reply }

        when:
        def r = script."${method}"(args)

        then:
        r.success == false
        r.error == "The hub refused ${action}: ${reason}".toString()
        r.note == "Read hub_get_radio_details(radio='${radio}', includeStatus=true) before repeating it.".toString()
        r.response == new JsonSlurper().parseText(reply)
        hubGet.calls*.path.contains(path)

        where:
        label                       | method          | args                                          | path                                   | reply                                      | action          | radio    | reason
        'hub_set_zwave enable'      | 'toolSetZwave'  | [enabled: true]                               | '/hub/zwave/enable/true'               | '{"success":false,"message":"radio busy"}' | 'enable'        | 'zwave'  | 'radio busy'
        'hub_set_zwave config'      | 'toolSetZwave'  | [longRangeChannel: 0]                         | '/hub/zwaveDetails/update'             | '{"success":false}'                        | 'config update' | 'zwave'  | 'no reason given'
        'hub_set_zigbee enable'     | 'toolSetZigbee' | [enabled: true]                               | '/hub/zigbee/enable/true'              | '{"success":false,"message":"radio busy"}' | 'enable'        | 'zigbee' | 'radio busy'
        'hub_set_zigbee pingDevice' | 'toolSetZigbee' | [pingDevice: [deviceId: '42', enabled: true]] | '/hub/zigbee/updatePingDevice/42/true' | '{"success":false,"message":"radio busy"}' | 'pingDevice'    | 'zigbee' | 'radio busy'
        'hub_set_zigbee settings'   | 'toolSetZigbee' | [rebuildOnReboot: true, pingInactive: true]   | '/hub/zigbee/updateSettings'           | '{"success":false}'                        | 'settings'      | 'zigbee' | 'no reason given'
        'hub_set_zigbee channel'    | 'toolSetZigbee' | [channel: 20, powerLevel: 8]                  | '/hub/zigbee/updateChannelAndPower'    | '{"success":false}'                        | 'channel/power' | 'zigbee' | 'no reason given'
    }

    def "#label that gets no answer in time leaves the outcome unknown"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, region: 'US', secureJoin: 1, longRangeChannel: 2]) }
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channels: [20], powerLevels: [8]]) }
        hubGet.register(path) { p -> throw new RuntimeException('Read timed out') }

        when:
        def r = script."${method}"(args)

        then:
        r.success == false
        r.outcome == 'unknown'
        r.error == "The ${what} got no answer in time.".toString()
        r.note == "The outcome is unknown. Read hub_get_radio_details(radio='${radio}') before repeating it.".toString()

        where:
        label                    | method          | args                         | path                                | what                          | radio
        'hub_set_zwave config'   | 'toolSetZwave'  | [longRangeChannel: 0]        | '/hub/zwaveDetails/update'          | 'Z-Wave config update'        | 'zwave'
        'hub_set_zigbee channel' | 'toolSetZigbee' | [channel: 20, powerLevel: 8] | '/hub/zigbee/updateChannelAndPower' | 'Zigbee channel/power update' | 'zigbee'
    }

    def "hub_set_zwave config sends nothing when the current settings cannot be read"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> throw new FakeHttpException(500) }

        when:
        def r = script.toolSetZwave([longRangeChannel: 0])

        then:
        r.success == false
        r.error == 'Could not read the current Z-Wave settings to keep them; nothing was sent.'
        r.note == "Read hub_get_radio_details(radio='zwave'), then retry."
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
    }

    def "_radioTimedOut finds a timeout cause whose message is null"() {
        expect:
        script._radioTimedOut(new RuntimeException(new java.net.SocketTimeoutException()))
        !script._radioTimedOut(new FakeHttpException(504))
    }

    // ---- Firmware start and restore: only an acceptance or an explicit refusal is read as one ----

    def "#action with #label is success:false"() {
        given:
        enableWrite()
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posts << path; reply }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: action, confirm: true] + args)

        then:
        posts.size() == 1
        r.success == false
        r.outcome == outcome
        r.error == error

        where:
        action                  | args                               | label       | reply                                                              | outcome   | error
        'device_firmware_start' | [nodeId: '12', fileName: 'fw.bin'] | 'a refusal' | [success: false, message: 'busy']                                  | null      | 'The hub did not start the firmware update: busy'
        'device_firmware_start' | [nodeId: '12', fileName: 'fw.bin'] | 'no reply'  | null                                                               | 'unknown' | "The hub's answer to the firmware update start was empty."
        'device_firmware_start' | [nodeId: '12', fileName: 'fw.bin'] | 'a page'    | [_unparseable: true, message: 'non-JSON body: <html>Login</html>'] | null      | 'The hub did not start the firmware update: non-JSON body: <html>Login</html>'
        'local_backup_restore'  | [importId: 'imp-1']                | 'a refusal' | [success: false, message: 'busy']                                  | null      | 'The hub did not start the restore: busy'
        'local_backup_restore'  | [importId: 'imp-1']                | 'no jobId'  | [success: true]                                                    | 'unknown' | "The hub's answer to the restore start was not recognised."
        'local_backup_restore'  | [importId: 'imp-1']                | 'no reply'  | null                                                               | 'unknown' | "The hub's answer to the restore start was empty."
        'local_backup_restore'  | [importId: 'imp-1']                | 'a page'    | [_unparseable: true, message: 'non-JSON body: <html>Login</html>'] | null      | 'The hub did not start the restore: non-JSON body: <html>Login</html>'
    }

    def "radio='thread' with nodeId is refused before any hub call"() {
        when:
        script.toolGetRadioDetails([radio: 'thread', nodeId: '5'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "nodeId applies to radio 'zwave' or 'matter', not 'thread'."
        hubGet.calls.isEmpty()
    }

    def "radio='thread' with an empty reply is a failure, not an empty read"() {
        given:
        hubGet.register(THREAD_PATH) { p -> '' }

        when:
        def r = script.toolGetRadioDetails([radio: 'thread'])

        then:
        r.success == false
        r.error == 'Thread query failed: empty response'
    }

    @spock.lang.Unroll
    def "dispatch: radio='thread' through #outer, hub answers=#respond (useGateways=#useGateways)"() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = useGateways
        hubGet.register(THREAD_PATH) { p ->
            if (!respond) throw new RuntimeException('HTTP 500')
            THREAD_DETAILS
        }
        Map leafArgs = [radio: 'Thread']

        when:
        def response = outer == 'hub_get_radio_details' ?
            mcpDriver.callTool(outer, leafArgs) : mcpDriver.callTool(outer, [tool: 'hub_get_radio_details', args: leafArgs])
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.id == mcpDriver.lastSentId
        (response.result.isError == true) == !respond
        respond ? inner.threadData.status == 'Disabled' : inner.error == 'Thread query failed: HTTP 500'
        hubGet.calls*.path == [THREAD_PATH]
        runInMillisCalls.isEmpty()

        where:
        outer                   | useGateways | respond
        'hub_get_radio_details' | false       | true
        'hub_read_diagnostics'  | true        | true
        'hub_manage_radio'      | true        | true
        'hub_get_radio_details' | false       | false
        'hub_read_diagnostics'  | true        | false
    }

    def "an unknown radio is refused with the four valid values before any hub call"() {
        when:
        script.toolGetRadioDetails([radio: 'bluetooth'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "radio must be 'zwave', 'zigbee', 'matter', or 'thread' (or omit for both Z-Wave and Zigbee)"
        hubGet.calls.isEmpty()
    }

    def "includeChannelScan reads the scan endpoint with a 90 s timeout under result.channelScan"() {
        given:
        def timeouts = []
        def mock = hubGet
        script.metaClass.hubInternalGet = { String p, Map pp = [:], Integer t = 30 ->
            if (p == '/hub/zigbeeChannelScanJson') timeouts << t
            mock.call(p, pp)
        }
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/zigbeeChannelScanJson') { p ->
            JsonOutput.toJson([[allowingJoin: false, channel: 11, extendedPanId: '00124B0001020304', lastHopLqi: 255,
                                lastHopRssi: -70, nwkUpdateId: 0, panId: 'A1B2', stackProfile: 2]])
        }

        when:
        def r = script.toolGetRadioDetails([radio: 'zigbee', includeChannelScan: true])

        then:
        r.channelScan*.channel == [11]
        r.channelScan[0].keySet() == ['allowingJoin', 'channel', 'extendedPanId', 'lastHopLqi', 'lastHopRssi',
                                      'nwkUpdateId', 'panId', 'stackProfile'] as Set
        timeouts == [90]
    }

    static final String SCAN_FAILED_NOTE = 'A scan may still be running: wait a minute before another scan, and check that the Zigbee radio is enabled.'
    static final String SCAN_GENERIC_ERROR = '/hub/zigbeeChannelScanJson returned an unexpected shape'

    @spock.lang.Unroll
    def "a failed channel scan is reported as an error, not as scan data, and the rest of the read stays: #label"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channel: 20]) }
        hubGet.register('/hub/zigbeeChannelScanJson', responder)
        List warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null ->
            if (level == 'warn') warnings << message
        }

        when:
        def r = script.toolGetRadioDetails([radio: 'zigbee', includeChannelScan: true])

        then:
        r.zigbeeData.channel == 20
        r.channelScan instanceof Map
        r.channelScan.keySet() == ['error', 'note'] as Set
        r.channelScan.error == error
        r.channelScan.note == SCAN_FAILED_NOTE
        warnings == ["hub_get_radio_details failed: ${error}${detail}".toString()]

        where:
        label               | responder                                                         | error                                                          | detail
        'fetch throws'      | { p -> throw new RuntimeException('Read timed out') }             | 'Failed to fetch /hub/zigbeeChannelScanJson: Read timed out'    | ''
        'empty body'        | { p -> '' }                                                       | SCAN_GENERIC_ERROR                                             | ' (empty body: )'
        // A web page is passed on as the hub's text, like any other non-scan reply.
        'HTML body'         | { p -> '<html><body>Login</body></html>' }                        | '<html><body>Login</body></html>'                              | ' (String: <html><body>Login</body></html>)'
        'short text'        | { p -> 'Zigbee radio is busy' }                                   | 'Zigbee radio is busy'                                         | ' (String: Zigbee radio is busy)'
        'long text'         | { p -> 'y' * 300 }                                                | 'y' * 200                                                      | " (String: ${'y' * 200})"
        'JSON object'       | { p -> JsonOutput.toJson([status: 'busy']) }                      | '{"status":"busy"}'                                            | ' (Map: {"status":"busy"})'
        'JSON with error'   | { p -> JsonOutput.toJson([error: 'Radio offline']) }              | 'Radio offline'                                                | ''
    }

    // Firmware 2.5.0+ sends no Hub Security credentials, so a refused scan is a hub fault like any other.
    def "a channel scan the hub refuses with HTTP #status is a failed scan, with the status in the error"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channel: 20]) }
        hubGet.register('/hub/zigbeeChannelScanJson') { p -> throw new FakeHttpException(status, message) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zigbee', includeChannelScan: true])

        then:
        r.zigbeeData.channel == 20
        r.channelScan.error == "Failed to fetch /hub/zigbeeChannelScanJson: ${error}".toString()
        r.channelScan.note == SCAN_FAILED_NOTE

        where:
        status | message                 | error
        401    | null                    | 'HTTP 401'
        403    | 'Forbidden'             | 'HTTP 403: Forbidden'
        500    | 'Internal Server Error' | 'HTTP 500: Internal Server Error'
    }

    // A hub with Zigbee off answers the scan endpoint with HTTP 500 (the error map); an empty list is not a failure.
    def "an empty channel scan row list is returned as the scan"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channel: 20]) }
        hubGet.register('/hub/zigbeeChannelScanJson') { p -> '[]' }

        when:
        def r = script.toolGetRadioDetails([radio: 'zigbee', includeChannelScan: true])

        then:
        r.channelScan == []
        r.zigbeeData.channel == 20
    }

    @spock.lang.Unroll
    def "the channel scan runs for a Zigbee or omitted radio: #label"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channel: 20]) }
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS }
        hubGet.register('/hub/zigbeeChannelScanJson') { p -> JsonOutput.toJson([[channel: 11]]) }
        Map args = [includeChannelScan: true]
        if (radio != null) args.radio = radio

        when:
        def r = script.toolGetRadioDetails(args)

        then:
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == scans
        r.channelScan == (scans ? [[channel: 11]] : null)
        // The scan lands at the top level in both shapes, beside zigbeeData or the zwave/zigbee pair.
        scans == 0 || (radio == null ? r.zigbee instanceof Map && r.zwave instanceof Map : r.zigbeeData instanceof Map)
        script._deviceSnapshotRead('hub_get_radio_details', args) == (scans == 1)

        where:
        label     | radio    | scans
        'zigbee'  | 'zigbee' | 1
        'Zigbee'  | 'Zigbee' | 1
        'omitted' | null     | 1
    }

    @spock.lang.Unroll
    def "includeChannelScan with radio='#radio' is refused before any hub call, and is no background read"() {
        when:
        script.toolGetRadioDetails([radio: radio, includeChannelScan: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "includeChannelScan applies to radio 'zigbee' or an omitted radio."
        hubGet.calls.isEmpty()
        !script._deviceSnapshotRead('hub_get_radio_details', [radio: radio, includeChannelScan: true])

        where:
        radio << ['zwave', 'matter', 'thread', 'Thread', 'ZWAVE']
    }

    @spock.lang.Unroll
    def "dispatch: includeChannelScan with radio='#radio' is refused through #outer with nothing reserved"() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = true
        Map leafArgs = [radio: radio, includeChannelScan: true]
        Map args = outer == 'hub_get_radio_details' ? leafArgs : [tool: 'hub_get_radio_details', args: leafArgs]

        when:
        def response = mcpDriver.callTool(outer, args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("includeChannelScan applies to radio 'zigbee' or an omitted radio.")
        hubGet.calls.isEmpty()
        runInMillisCalls.isEmpty()
        mrtrRecords().isEmpty()

        where:
        outer                   | radio
        'hub_get_radio_details' | 'matter'
        'hub_read_diagnostics'  | 'Thread'
        'hub_manage_radio'      | 'zwave'
    }

    @spock.lang.Unroll
    def "hub_get_radio_details refuses a non-boolean includeChannelScan before any hub call: #value"() {
        when:
        script.toolGetRadioDetails([radio: 'zigbee', includeChannelScan: value])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "includeChannelScan must be a boolean (true or false), got: ${value instanceof String ? "'" + value + "'" : value}".toString()
        hubGet.calls.isEmpty()

        where:
        value << ['true', 'false', 1, 0]
    }

    @spock.lang.Unroll
    def "dispatch: a non-boolean includeChannelScan is refused without a scan through #outer"() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = true
        Map leafArgs = [radio: 'zigbee', includeChannelScan: 'true']
        Map args = outer == 'hub_get_radio_details' ? leafArgs : [tool: 'hub_get_radio_details', args: leafArgs]

        when:
        def response = mcpDriver.callTool(outer, args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('includeChannelScan must be a boolean (true or false), got: \'true\'')
        hubGet.calls.isEmpty()
        runInMillisCalls.isEmpty()

        where:
        outer << ['hub_get_radio_details', 'hub_read_diagnostics', 'hub_manage_radio']
    }

    def "unknown radio actions throw IllegalArgumentException"() {
        when: script.toolCallZwave([action: 'bogus'])
        then: thrown(IllegalArgumentException)

        when: script.toolCallZigbee([action: 'bogus'])
        then: thrown(IllegalArgumentException)

        when: script.toolCallMatter([action: 'bogus'])
        then: thrown(IllegalArgumentException)
    }

    // ---- Final-pass additions: pollers, node_replace_stop, zigbee settings/ping, matter per-node, null-fix ----

    def "hub_call_zwave node_replace_stop POSTs to /hub/zwave/nodeReplace/stop"() {
        given:
        def posted = []
        script.metaClass.hubInternalPost = { String path, Map body = null, int t = 30, boolean retry = false ->
            posted << path; 'stopped'
        }

        when:
        def r = script.toolCallZwave([action: 'node_replace_stop'])

        then:
        posted == ['/hub/zwave/nodeReplace/stop']
        r.success == true
        r.action == 'node_replace_stop'
    }

    def "hub_get_radio_details radio='matter' + nodeId polls matterPairDeviceStatus (not the zwave node-state)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/matterPairDeviceStatus?nodeId=3001') { p -> JsonOutput.toJson([initMap: [stage: 'node 3001'], deviceMap: [:]]) }

        when:
        def r = script.toolGetRadioDetails([radio: 'matter', nodeId: '3001'])

        then:
        r.matterPairStatus == [initMap: [stage: 'node 3001'], deviceMap: [:]]
        !r.containsKey('nodeState')
    }

    def "includeStatus attaches each lifecycle poller under its own key"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: true]) }
        ['/hub/zwaveRepair2Status', '/hub/checkZwaveRepairRunning', '/hub/getZwaveExcludeModeStatus',
         '/hub/searchZwaveDevices', '/hub/zwave2/antennaTestProgress', '/hub/zwave/nodeReplace/status',
         '/hub/zigbeeInfo/status', '/hub/zwave2/updateStatus',
         '/hub/zwave/localBackup/status', '/hub/zwave/deviceFirmware/batchProgress',
         '/hub/zwave/updateHubFirmwareStatus'].each { ep ->
            hubGet.register(ep) { p -> JsonOutput.toJson([from: ep]) }
        }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then: 'a failed poll would carry an error map instead of its own route'
        r.status == [
            zwaveRepair: [from: '/hub/zwaveRepair2Status'],
            zwaveRepairRunning: [from: '/hub/checkZwaveRepairRunning'],
            zwaveExclude: [from: '/hub/getZwaveExcludeModeStatus'],
            zwaveJoinDiscovery: [from: '/hub/searchZwaveDevices'],
            zwaveAntennaTest: [from: '/hub/zwave2/antennaTestProgress'],
            zwaveNodeReplace: [from: '/hub/zwave/nodeReplace/status'],
            zigbee: [from: '/hub/zigbeeInfo/status'],
            zwaveJs: [from: '/hub/zwave2/updateStatus'],
            zwaveLocalBackup: [from: '/hub/zwave/localBackup/status'],
            zwaveFirmwareBatch: [from: '/hub/zwave/deviceFirmware/batchProgress'],
            zwaveChipFirmware: [from: '/hub/zwave/updateHubFirmwareStatus']
        ]
    }

    def "hub_set_zigbee settings merge preserves the unspecified flag"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([rebuildNetworkOnReboot: false, inactiveDevicePingEnabled: true]) }
        hubGet.register('/hub/zigbee/updateSettings?rebuildNetworkOnReboot=true&inactiveDevicePingEnabled=true') { p -> 'ok' }

        when:
        def r = script.toolSetZigbee([rebuildOnReboot: true])

        then:
        r.success == true
        r.rebuildNetworkOnReboot == true
        r.inactiveDevicePingEnabled == true   // preserved from current state
    }

    def "hub_set_zigbee settings 404 (no Zigbee radio) names an absent radio, not a credential problem"() {
        given:
        // Current state reads fine; the updateSettings write 404s -- on the e2e hub that means
        // the Zigbee radio is absent/disabled, NOT a Hub Security credential failure.
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([rebuildNetworkOnReboot: false, inactiveDevicePingEnabled: false]) }
        hubGet.register('/hub/zigbee/updateSettings?rebuildNetworkOnReboot=true&inactiveDevicePingEnabled=false') { p ->
            throw new FakeHttpException(404)
        }

        when:
        def r = script.toolSetZigbee([rebuildOnReboot: true])

        then:
        r.success == false
        // (a) the mock's composed path?query key pins EXACTLY the zigbee updateSettings
        // request with both query flags (production sends the bare path + a query map)
        hubGet.calls*.key.contains('/hub/zigbee/updateSettings?rebuildNetworkOnReboot=true&inactiveDevicePingEnabled=false')
        // (b) the note names an absent Zigbee radio and does NOT mislead toward credentials
        r.note?.contains('Zigbee radio')
        r.note?.toLowerCase()?.contains('absent')
        !r.note?.toLowerCase()?.contains('credential')
    }

    def "hub_set_zigbee settings non-404 fault names the radio state and the HTTP status"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([rebuildNetworkOnReboot: false, inactiveDevicePingEnabled: false]) }
        hubGet.register('/hub/zigbee/updateSettings?rebuildNetworkOnReboot=true&inactiveDevicePingEnabled=false') { p ->
            throw new FakeHttpException(403)
        }

        when:
        def r = script.toolSetZigbee([rebuildOnReboot: true])

        then: 'firmware 2.5.0+ sends no Hub Security credentials, so the note no longer points at them'
        r.success == false
        r.error == 'Zigbee settings update failed: HTTP 403'
        r.note == "Check that the Zigbee radio is enabled (hub_get_radio_details(radio='zigbee'))."
    }

    def "hub_set_zigbee pingDevice toggles per-device keep-alive ping"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/device/fullJson/42') { JsonOutput.toJson([device: [id: 42]]) }
        hubGet.register('/hub/zigbee/updatePingDevice/42/true') { p -> 'ok' }

        when:
        def r = script.toolSetZigbee([pingDevice: [deviceId: '42', enabled: true]])

        then:
        r.success == true
        r.pingDevice.deviceId == '42'
        r.pingDevice.enabled == true
    }

    def "hub_set_zwave long-range-only config does not NPE when region is absent"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, secureJoin: 0]) }   // no region key
        hubGet.register('/hub/zwaveDetails/update?enabled=true&secureJoin=0&longRangeChannel=1') { p -> 'ok' }

        when:
        def r = script.toolSetZwave([longRangeChannel: 1])

        then:
        r.success == true   // null region param filtered out, no NullPointerException
    }

    def "hub_set_zigbee with no operation specified is rejected"() {
        when: script.toolSetZigbee([:])
        then: thrown(IllegalArgumentException)
    }

    @spock.lang.Unroll
    def "hub_set_zigbee pingDevice requires {deviceId, enabled} and refuses other keys: #label"() {
        when:
        script.toolSetZigbee([pingDevice: pingDevice])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == expected
        hubGet.calls.isEmpty()

        where:
        label           | pingDevice                                     | expected
        'no deviceId'   | [enabled: true]                                | 'pingDevice requires {deviceId, enabled} -- toggle keep-alive pinging for one Zigbee device.'
        'not a map'     | 'not-a-map'                                    | 'pingDevice must be an object with deviceId, enabled.'
        'old device_id' | [deviceId: '5', enabled: true, device_id: '5'] | 'Unknown pingDevice field(s): device_id. Valid: deviceId, enabled.'
        'string enabled'| [deviceId: '5', enabled: 'true']               | 'pingDevice.enabled must be a boolean (true or false), got: \'true\''
        'numeric enabled'| [deviceId: '5', enabled: 1]                   | 'pingDevice.enabled must be a boolean (true or false), got: 1'
    }

    @spock.lang.Unroll
    def "hub_set_zigbee refuses more than one operation group before any hub call: #label"() {
        given:
        enableWrite()

        when:
        script.toolSetZigbee(args + [confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('One operation per call; got [')
        named.every { ex.message.contains(it) }
        hubGet.calls.isEmpty()

        where:
        label                       | args                                                               | named
        'enabled + pingDevice'      | [enabled: false, pingDevice: [deviceId: '5', enabled: true]]       | ['enabled', 'pingDevice']
        'enabled + channel'         | [enabled: true, channel: 20, powerLevel: 8]                        | ['enabled', 'channel', 'powerLevel']
        'channel + settings'        | [powerLevel: 8, pingInactive: true]                                | ['powerLevel', 'pingInactive']
        'settings + pingDevice'     | [rebuildOnReboot: true, pingDevice: [deviceId: '5', enabled: true]] | ['rebuildOnReboot', 'pingDevice']
        'enabled null + settings'   | [enabled: null, rebuildOnReboot: false]                            | ['enabled', 'rebuildOnReboot']
        // A group's type error still loses to the group refusal: the order is groups, then types.
        'string enabled + channel'  | [enabled: 'true', channel: 20, powerLevel: 8]                      | ['enabled', 'channel']
    }

    @spock.lang.Unroll
    def "hub_set_zigbee refuses a non-boolean #name before any hub call or confirm check: #value"() {
        when:
        // No confirm and no backup: a refusal from the confirm gate would carry SAFETY CHECK text instead.
        script.toolSetZigbee([(name): value])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "${name} must be a boolean (true or false), got: ${value instanceof String ? "'" + value + "'" : value}".toString()
        hubGet.calls.isEmpty()

        where:
        name              | value
        'enabled'         | 'true'
        'enabled'         | 'false'
        'enabled'         | 1
        'enabled'         | null
        'rebuildOnReboot' | 'true'
        'pingInactive'    | 'true'
        'pingInactive'    | 0
    }

    def "dispatch: hub_set_zigbee refusals change nothing: #label"() {
        given:
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_zigbee', args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label                   | args                                                                            | expected
        'string enabled'        | [enabled: 'true', confirm: true]                                                | 'enabled must be a boolean (true or false), got: \'true\''
        'null enabled'          | [enabled: null, confirm: true]                                                  | 'enabled must be a boolean (true or false), got: null'
        'string rebuildOnReboot'| [rebuildOnReboot: 'true']                                                       | 'rebuildOnReboot must be a boolean (true or false), got: \'true\''
        'string pingInactive'   | [pingInactive: 'false']                                                         | 'pingInactive must be a boolean (true or false), got: \'false\''
        'enabled + pingDevice'  | [enabled: false, confirm: true, pingDevice: [deviceId: '5', enabled: true]]     | 'One operation per call; got ['
        'settings + pingDevice' | [rebuildOnReboot: true, pingDevice: [deviceId: '5', enabled: true]]             | 'One operation per call; got ['
    }

    // A non-boolean enabled is refused (coerced, a string "true" would read as false and disable the radio), and
    // region is never sent.
    @spock.lang.Unroll
    def "dispatch: hub_set_zwave refuses #label before any hub call or confirm check"() {
        given:
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_zwave', args)
        String error = mcpDriver.parseInner(response).error

        then:
        response.result.isError == true
        error.startsWith(expected)
        args.keySet().findAll { it != 'confirm' }.every { error.contains(it) }
        !error.contains('SAFETY CHECK')
        hubGet.calls.isEmpty()

        where:
        label                        | args                                  | expected
        'string enabled'             | [enabled: 'true']                     | 'enabled must be a boolean (true or false), got: \'true\''
        'string enabled with confirm'| [enabled: 'true', confirm: true]      | 'enabled must be a boolean (true or false), got: \'true\''
        'numeric enabled'            | [enabled: 1]                          | 'enabled must be a boolean (true or false), got: 1'
        'null enabled'               | [enabled: null]                       | 'enabled must be a boolean (true or false), got: null'
        // region is not in the schema: each hub's radio is made for its region, and the update resends it unchanged.
        'region with enabled'        | [enabled: false, region: 'EU']        | 'Unknown hub_set_zwave argument: region'
        'enabled + longRangeChannel' | [enabled: true, longRangeChannel: 1]  | 'One operation per call; got ['
        'zwaveJs alone rule kept'    | [zwaveJs: true, enabled: true]        | 'zwaveJs switches the Z-Wave stack and reboots the hub; send it on its own call'
    }

    def "hub_set_zigbee settings refuses to fabricate an unspecified flag when current state lacks it"() {
        given:
        // zigbeeDetails comes back MISSING inactiveDevicePingEnabled while pingInactive is omitted;
        // updateSettings is intentionally NOT registered so the only success path is the refuse guard.
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([rebuildNetworkOnReboot: false]) }

        when:
        def r = script.toolSetZigbee([rebuildOnReboot: true])

        then:
        r.success == false                       // did NOT silently write inactiveDevicePingEnabled=false
        r.error?.contains('ping-inactive')       // refused for the unreadable flag, not a hub-fault throw
    }

    def "dispatch: hub_call_zwave node_replace_stop routes through executeTool"() {
        given:
        settingsMap.enableWrite = true
        def posted = []
        script.metaClass.hubInternalPost = { String path, Map body = null, int t = 30, boolean retry = false ->
            posted << path; 'stopped'
        }

        when:
        def r = script.executeTool('hub_call_zwave', [action: 'node_replace_stop'])

        then:
        posted == ['/hub/zwave/nodeReplace/stop']
        r.success == true
    }

    def "dispatch: hub_set_zigbee pingDevice routes through executeTool"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/device/fullJson/42') { JsonOutput.toJson([device: [id: 42]]) }
        hubGet.register('/hub/zigbee/updatePingDevice/42/false') { p -> 'ok' }

        when:
        def r = script.executeTool('hub_set_zigbee', [pingDevice: [deviceId: '42', enabled: false]])

        then:
        r.success == true
        r.pingDevice.deviceId == '42'
    }

    // ---- hub_call_matter thread_ actions ----
    // Hub refusals were captured on 2.5.3.149 (a C-7 without a Thread chip); the success replies
    // could not be produced there, so their stubs follow the Thread page's own reads.

    private List stubThreadPost(Map reply) {
        def posted = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posted << [path: path, body: new JsonSlurper().parseText(body)]; reply
        }
        return posted
    }

    def "hub_call_matter thread_ refuses a missing or malformed argument before any hub call: #label"() {
        given:
        enableWrite()
        def posted = stubThreadPost([success: true])

        when:
        script.toolCallMatter(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        hubGet.calls.isEmpty()
        posted.isEmpty()

        where:
        label                       | args                                                  | needle
        'no action'                 | [:]                                                   | 'action is required. Valid: enable, disable, pair, cancel_pair'
        'set_channel w/o channel'   | [action: 'thread_set_channel']                               | 'thread_set_channel requires channel'
        'set_channel text channel'  | [action: 'thread_set_channel', channel: 'abc']               | "channel must be a whole number"
        'network_create bad channel'| [action: 'thread_network_create', channel: 1.5]              | "channel must be a whole number"
        'network_join w/o ip'       | [action: 'thread_network_join']                              | 'thread_network_join requires ipAddress'
        'network_join blank ip'     | [action: 'thread_network_join', ipAddress: '  ']             | 'thread_network_join requires ipAddress'
        'disable w/o confirm'       | [action: 'thread_disable']                                   | 'SAFETY CHECK FAILED'
        'network_detach w/o confirm'| [action: 'thread_network_detach']                            | 'SAFETY CHECK FAILED'
        'unknown action'            | [action: 'scan']                                      | /Unknown action 'scan'/
        'unknown thread_ action'    | [action: 'thread_scan']                               | "Unknown action 'thread_scan'. Valid: enable, disable, pair"
        'a Thread arg on a Matter action' | [action: 'pair', channel: 15]                   | "channel does not apply to action 'pair': it is for the thread_ actions."
        // A stray key is named before a missing field or the confirm gate.
        'network_create ipAddress'  | [action: 'thread_network_create', ipAddress: '10.0.0.2']     | "ipAddress does not apply to action 'thread_network_create'. Nothing was changed. Valid: action, channel."
        'enable channel'            | [action: 'thread_enable', channel: 15]                       | "channel does not apply to action 'thread_enable'. Nothing was changed. Valid: action."
        'disable channel'           | [action: 'thread_disable', channel: 15]                      | "channel does not apply to action 'thread_disable'. Nothing was changed. Valid: action, confirm."
        'log_snapshot two strays'   | [action: 'thread_log_snapshot', ipAddress: 'x', channel: 15] | "channel, ipAddress do not apply to action 'thread_log_snapshot'. Nothing was changed. Valid: action."
        'set_channel stray, no channel' | [action: 'thread_set_channel', ipAddress: 'x']           | "ipAddress does not apply to action 'thread_set_channel'. Nothing was changed. Valid: action, channel."
        'enable confirm'            | [action: 'thread_enable', confirm: true]                     | "confirm does not apply to action 'thread_enable'."
    }

    def "hub_call_matter thread_disable without a recent backup is refused before the disable"() {
        given:
        settingsMap.enableWrite = true
        hubGet.register('/hub2/localBackups') { p -> '[]' }

        when:
        script.toolCallMatter([action: 'thread_disable', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('BACKUP REQUIRED')
        !hubGet.calls.any { it.path.startsWith('/hub/thread/') }
    }

    def "hub_call_matter thread_enable sends one GET, then reads Thread back and returns enabled + status"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/enable/true') { p -> '{"success":true}' }
        def enabled = new JsonSlurper().parseText(THREAD_DETAILS) + [enabled: true, threadRcpDetected: true, status: 'Running']
        hubGet.register(THREAD_PATH) { p -> JsonOutput.toJson(enabled) }

        when:
        def r = script.toolCallMatter([action: 'thread_enable'])

        then:
        hubGet.calls*.key == ['/hub/thread/enable/true', THREAD_PATH]
        r.success == true
        r.action == 'thread_enable'
        r.enabled == true
        r.status == 'Running'
        !r.containsKey('note')
    }

    def "hub_call_matter thread_disable with confirm GETs enable/false and confirms the read-back"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/enable/false') { p -> '{"success":true}' }
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS }

        when:
        def r = script.toolCallMatter([action: 'thread_disable', confirm: true])

        then:
        hubGet.calls*.key == ['/hub/thread/enable/false', THREAD_PATH]
        r.success == true
        r.enabled == false
        r.status == 'Disabled'
        r.note.contains('threadRcpDetected is false')
    }

    def "hub_call_matter thread_enable whose read-back still shows Thread off is success:false"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/enable/true') { p -> '{"success":true}' }
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS }

        when:
        def r = script.toolCallMatter([action: 'thread_enable'])

        then:
        r.success == false
        r.error == 'The hub accepted the request but Thread still reads disabled.'
        r.enabled == false
        r.status == 'Disabled'
        r.note.contains('no Thread radio')
    }

    def "hub_call_matter thread_enable with an unreadable read-back says so instead of guessing"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/enable/true') { p -> '{"success":true}' }
        hubGet.register(THREAD_PATH) { p -> throw new FakeHttpException(500) }

        when:
        def r = script.toolCallMatter([action: 'thread_enable'])

        then:
        r.success == true
        !r.containsKey('enabled')
        r.note.contains('could not be read back')
    }

    def "hub_call_matter thread_ maps the hub's HTTP 200 refusal of #action to success:false with the hub's text"() {
        given:
        enableWrite()
        def refusal = [success: false, error: hubError]
        def posted = stubThreadPost(refusal)
        if (getKey) hubGet.register(getKey) { p -> JsonOutput.toJson(refusal) }
        if (pre) hubGet.register(THREAD_PATH) { p -> pre }

        when:
        def r = script.toolCallMatter(args)

        then:
        r.success == false
        r.action == action
        r.error == "The hub refused ${action}: ${hubError}".toString()
        r.response == refusal
        hubGet.calls*.key == (pre ? [THREAD_PATH] : []) + (getKey ? [getKey] : [])
        posted*.path == (postPath ? [postPath] : [])

        where:
        action           | args                                                   | pre            | getKey                                  | postPath                     | hubError
        'thread_enable' | [action: 'thread_enable']                                     | null           | '/hub/thread/enable/true'               | null                         | 'Local hub identity verification failed: missing or unreadable identity file: x'
        'thread_set_channel' | [action: 'thread_set_channel', channel: 30]                   | null           | null                                    | '/hub/thread/channel'        | 'Thread channel must be between 11 and 26'
        'thread_network_create' | [action: 'thread_network_create', channel: 15]                | THREAD_DETAILS | '/hub/thread/network/create?channel=15' | null                         | 'Thread is disabled'
        'thread_log_snapshot' | [action: 'thread_log_snapshot']                               | null           | '/hub/thread/createLogSnapshot'         | null                         | 'Log snapshot script not found.'
        'thread_network_detach' | [action: 'thread_network_detach', confirm: true]              | THREAD_FORMED  | null                                    | '/hub/thread/network/detach' | 'Thread is disabled'
    }

    def "hub_call_matter thread_network_join with an ipAddress the hub rejects passes the hub's text through"() {
        given:
        enableWrite()
        def posted = stubThreadPost([success: false, error: 'Border router IP address is required'])

        when:
        def r = script.toolCallMatter([action: 'thread_network_join', ipAddress: ' 192.168.1.50 '])

        then:
        posted == [[path: '/hub/thread/network/import', body: [ipAddress: '192.168.1.50']]]
        r.success == false
        r.error == 'The hub refused thread_network_join: Border router IP address is required'
    }

    def "hub_call_matter thread_set_channel POSTs {channel} and returns the change delay"() {
        given:
        enableWrite()
        def posted = stubThreadPost([success: true, threadChannelChangeDelayMs: 300000])

        when:
        def r = script.toolCallMatter([action: 'thread_set_channel', channel: '15'])

        then:
        posted == [[path: '/hub/thread/channel', body: [channel: 15]]]
        hubGet.calls.isEmpty()
        r.success == true
        r.channel == 15
        r.threadChannelChangeDelayMs == 300000
        r.note.contains('threadChannelChangeInProgress')
    }

    def "hub_call_matter thread_set_channel omits the delay when the hub does not report one"() {
        given:
        enableWrite()
        stubThreadPost([success: true])

        when:
        def r = script.toolCallMatter([action: 'thread_set_channel', channel: 20])

        then:
        r.success == true
        !r.containsKey('threadChannelChangeDelayMs')
        r.message == 'Thread channel change to 20 accepted by the hub.'
        r.note.contains('threadChannelChangeRemainingMs')
    }

    def "hub_call_matter thread_network_create without a channel sends no query and reports a still-attaching router"() {
        given:
        enableWrite()
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS }
        hubGet.register('/hub/thread/network/create') { p -> '{"success":true,"otbrAttached":false}' }

        when:
        def r = script.toolCallMatter([action: 'thread_network_create'])

        then:
        hubGet.calls*.key == [THREAD_PATH, '/hub/thread/network/create']
        r.success == true
        r.otbrAttached == false
        r.note.contains("hub_get_radio_details(radio='thread')")
    }

    def "hub_call_matter thread_network_join POSTs {ipAddress} and reports an attached router"() {
        given:
        enableWrite()
        def posted = stubThreadPost([success: true, otbrAttached: true])

        when:
        def r = script.toolCallMatter([action: 'thread_network_join', ipAddress: 'fd00::1'])

        then:
        posted == [[path: '/hub/thread/network/import', body: [ipAddress: 'fd00::1']]]
        r.success == true
        r.otbrAttached == true
        r.message == 'Thread network import from fd00::1 accepted by the hub.'
        r.note.startsWith('The hub reports the border router attached')
    }

    def "hub_call_matter thread_network_detach with confirm POSTs {} and passes the Thread details through"() {
        given:
        enableWrite()
        def details = new JsonSlurper().parseText(THREAD_DETAILS)
        def posted = stubThreadPost(details)
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }

        when:
        def r = script.toolCallMatter([action: 'thread_network_detach', confirm: true])

        then:
        posted == [[path: '/hub/thread/network/detach', body: [:]]]
        r.success == true
        r.message == 'Thread network detach accepted by the hub.'
        r.note.contains("hub_get_radio_details(radio='thread')")
        r.response == details
    }

    def "hub_call_matter thread_discover_border_routers returns borderRouters and the discovery state"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/borderRouters/json') { p ->
            '{"running":false,"discovery":{"running":true,"lastScanCompletedAt":0,"lastScanServiceCount":0,"lastScanError":"","borderRouterCount":0},"borderRouters":[]}'
        }

        when:
        def r = script.toolCallMatter([action: 'thread_discover_border_routers'])

        then:
        hubGet.calls*.key == ['/hub/thread/borderRouters/json']
        r.success == true
        r.borderRouters == []
        r.discovery.running == true
        r.note.contains("action='thread_network_join'")
        r.response.running == false
    }

    // An answer without borderRouters is not "none found": the caller sees what the hub said.
    def "hub_call_matter thread_discover_border_routers returns the hub's answer when it has no borderRouters"() {
        given:
        hubGet.register('/hub/thread/borderRouters/json') { p -> '{"running":true}' }

        when:
        def r = script.toolCallMatter([action: 'thread_discover_border_routers'])

        then:
        r.success == true
        r.borderRouters == []
        r.response == [running: true]
    }

    def "radio='thread' rethrows the path guard instead of reporting a hub fault"() {
        given:
        hubGet.register(THREAD_PATH) { p -> throw new IllegalStateException('path guard') }

        when:
        script.toolGetRadioDetails([radio: 'thread'])

        then:
        def e = thrown(IllegalStateException)
        e.message == 'path guard'
    }

    def "hub_call_matter thread_stop_discovery GETs the stop route and returns running"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/borderRouters/stop') { p -> '{"success":true,"running":false}' }

        when:
        def r = script.toolCallMatter([action: 'thread_stop_discovery'])

        then:
        hubGet.calls*.key == ['/hub/thread/borderRouters/stop']
        r.success == true
        r.running == false
    }

    def "hub_call_matter thread_ reports a thrown hub fault as success:false: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/thread/createLogSnapshot') { p -> throw fault }

        when:
        def r = script.toolCallMatter([action: 'thread_log_snapshot'])

        then:
        r.success == false
        r.action == 'thread_log_snapshot'
        r.error == error
        r.note.startsWith(note)

        where: 'an HTTP status is the hub refusing; only a fault with none leaves the outcome unknown'
        label        | fault                                    | error                                              | note
        'HTTP 500'   | new FakeHttpException(500)               | "Thread action 'thread_log_snapshot' failed: HTTP 500"     | "The hub answered HTTP 500: read hub_get_radio_details(radio='thread') before repeating it; threadRcpDetected there says whether the hub has a Thread radio."
        'no status'  | new RuntimeException('Read timed out')   | "Thread action 'thread_log_snapshot' failed: Read timed out" | "The outcome is unknown: read hub_get_radio_details(radio='thread') before repeating it; threadRcpDetected there says whether the hub has a Thread radio."
    }

    // A non-JSON POST reply arrives as hubInternalPostJson's own _unparseable map; a GET as the raw text.
    def "hub_call_matter thread_ #action with #label is success:false"() {
        given:
        enableWrite()
        def posted = stubThreadPost(postReply)
        if (getKey) hubGet.register(getKey) { p -> getReply }
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }
        List warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null ->
            if (level == 'warn') warnings << message
        }

        when:
        def r = script.toolCallMatter(args)

        then:
        r.success == false
        r.action == action
        r.error == expected
        r.note.contains("hub_get_radio_details(radio='thread')")
        posted.size() == (getKey ? 0 : 1)
        // A non-JSON reply is logged, never echoed.
        boolean nonJson = expected.endsWith('with JSON.')
        r.containsKey('response') == !nonJson
        !r.note.contains('Hub Security')
        !r.toString().contains('<html')
        warnings.size() == (nonJson ? 1 : 0)
        !nonJson || warnings[0].startsWith("Thread ${action}: the hub answered ")

        where:
        action                    | label          | args                                        | getKey                            | getReply             | postReply                                    | expected
        'thread_set_channel' | 'no reply'     | [action: 'thread_set_channel', channel: 15]        | null                              | null                 | null                                         | 'The hub returned no answer to thread_set_channel.'
        'thread_set_channel' | 'a page'       | [action: 'thread_set_channel', channel: 15]        | null                              | null                 | [_unparseable: true, message: 'hub returned a non-JSON body from /hub/thread/channel: <html>'] | 'The hub did not answer thread_set_channel with JSON.'
        'thread_network_detach' | 'no reply'     | [action: 'thread_network_detach', confirm: true]   | null                              | null                 | null                                         | 'The hub returned no answer to thread_network_detach.'
        'thread_network_detach' | 'a page'       | [action: 'thread_network_detach', confirm: true]   | null                              | null                 | [_unparseable: true, message: 'hub returned a non-JSON body from /hub/thread/network/detach: <html>'] | 'The hub did not answer thread_network_detach with JSON.'
        'thread_log_snapshot' | 'no reply'     | [action: 'thread_log_snapshot']                    | '/hub/thread/createLogSnapshot'   | ''                   | null                                         | 'The hub returned no answer to thread_log_snapshot.'
        'thread_log_snapshot' | 'plain text'   | [action: 'thread_log_snapshot']                    | '/hub/thread/createLogSnapshot'   | 'Snapshot saved'     | null                                         | 'The hub did not answer thread_log_snapshot with JSON.'
        'thread_discover_border_routers' | 'no reply'     | [action: 'thread_discover_border_routers']         | '/hub/thread/borderRouters/json'  | ''                   | null                                         | 'The hub returned no answer to thread_discover_border_routers.'
        'thread_discover_border_routers' | 'a page'       | [action: 'thread_discover_border_routers']         | '/hub/thread/borderRouters/json'  | '<html>Login</html>' | null                                         | 'The hub did not answer thread_discover_border_routers with JSON.'
    }

    @spock.lang.Unroll
    def "dispatch: hub_call_matter thread_ #label (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/thread/borderRouters/json') { p -> '{"discovery":{"running":true},"borderRouters":[]}' }

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_radio', [tool: 'hub_call_matter', args: leafArgs]) :
            mcpDriver.callTool('hub_call_matter', leafArgs)
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        (response.result.isError == true) == refused
        refused ? inner.error.contains(needle) : inner.success == true
        hubGet.calls*.path == (refused ? [] : ['/hub/thread/borderRouters/json'])

        where:
        label                       | leafArgs                                   | refused | needle                          | useGateways
        'refuses a missing channel' | [action: 'thread_set_channel']                    | true    | 'thread_set_channel requires channel'  | true
        'refuses a missing channel' | [action: 'thread_set_channel']                    | true    | 'thread_set_channel requires channel'  | false
        'refuses detach w/o confirm'| [action: 'thread_network_detach']                 | true    | 'SAFETY CHECK FAILED'           | true
        'refuses an unknown arg'    | [action: 'thread_enable', channelId: 3]           | true    | 'channelId'                     | false
        'discovers border routers'  | [action: 'thread_discover_border_routers']        | false   | null                            | true
        'discovers border routers'  | [action: 'thread_discover_border_routers']        | false   | null                            | false
    }

    // ---- hub_call_matter reinstall / unpair ----

    def "hub_call_matter #action refuses before any hub call: #label"() {
        given:
        enableWrite()
        settingsMap.selectedDevices = [new TestDevice(id: 42)]

        when:
        script.toolCallMatter(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        hubGet.calls.isEmpty()

        where:
        action      | label              | args                                                | needle
        'reinstall' | 'no confirm'       | [action: 'reinstall']                               | 'SAFETY CHECK FAILED'
        'unpair'    | 'no deviceId'      | [action: 'unpair', confirm: true]                   | 'unpair requires deviceId'
        'unpair'    | 'non-digit id'     | [action: 'unpair', deviceId: 'abc', confirm: true]  | 'deviceId must contain only decimal digits'
        'unpair'    | 'device not selected' | [action: 'unpair', deviceId: '99', confirm: true] | 'Device not found: 99'
        'unpair'    | 'no confirm'       | [action: 'unpair', deviceId: '42']                  | 'SAFETY CHECK FAILED'
    }

    def "hub_call_matter reinstall GETs /hub/matter/reinstall and points at installInProgress"() {
        given:
        enableWrite()
        hubGet.register('/hub/matter/reinstall') { p -> '{"success":true}' }

        when:
        def r = script.toolCallMatter([action: 'reinstall', confirm: true])

        then:
        hubGet.calls*.key == ['/hub/matter/reinstall']
        r.success == true
        r.action == 'reinstall'
        r.note.contains('installInProgress')
    }

    def "hub_call_matter reinstall the hub could not start is success:false"() {
        given:
        enableWrite()
        hubGet.register('/hub/matter/reinstall') { p -> '{"success":false}' }

        when:
        def r = script.toolCallMatter([action: 'reinstall', confirm: true])

        then:
        r.success == false
        r.error == 'The hub could not start the Matter installation: no reason given'
        r.note.contains('installInProgress')
        r.response == [success: false]
    }

    def "hub_call_matter reinstall answered with text is success:false with the hub's text"() {
        given:
        enableWrite()
        hubGet.register('/hub/matter/reinstall') { p -> '<html><body>Login</body></html>' }

        when:
        def r = script.toolCallMatter([action: 'reinstall', confirm: true])

        then:
        r.success == false
        r.error == 'The hub could not start the Matter installation: <html><body>Login</body></html>'
        r.note.contains('installInProgress')
        r.response == '<html><body>Login</body></html>'
    }

    def "hub_call_matter unpair GETs /hub/matter/unpair with deviceId and asks the caller to verify"() {
        given:
        enableWrite()
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true, devices: [[id: 42, nodeId: '3', name: 'Plug']]]) }
        hubGet.register('/hub/matter/unpair?deviceId=42') { p -> '' }

        when:
        def r = script.toolCallMatter([action: 'unpair', deviceId: 42, confirm: true])

        then:
        hubGet.calls*.key == ['/hub/matterDetails/json', '/hub/matter/unpair?deviceId=42']
        r.success == true
        r.deviceId == '42'
        r.message == 'Matter unpair requested.'
        r.note.contains('matterData.devices')
    }

    def "hub_call_matter unpair refuses before the unpair when the hub's Matter list rules it out: #label"() {
        given:
        enableWrite()
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/hub/matterDetails/json') { p -> if (details instanceof Exception) throw details; details }

        when:
        def r = script.toolCallMatter([action: 'unpair', deviceId: '42', confirm: true])

        then:
        r.success == false
        r.error.contains(fragment)
        !hubGet.calls*.key.any { it.startsWith('/hub/matter/unpair') }

        where:
        label                 | details                                                              | fragment
        'node id, not id'     | JsonOutput.toJson([enabled: true, devices: [[id: 9, nodeId: '42']]]) | 'Device 42 is not a Matter device on this hub; nothing was unpaired.'
        'no Matter devices'   | JsonOutput.toJson([enabled: true, devices: []])                      | 'Device 42 is not a Matter device on this hub; nothing was unpaired.'
        'list unreadable'     | '<html>Login</html>'                                                 | "The hub's Matter device list could not be read; nothing was unpaired."
        'list read HTTP 500'  | new FakeHttpException(500)                                           | "The hub's Matter device list could not be read; nothing was unpaired."
        'Matter off, no list' | JsonOutput.toJson([enabled: false, installed: false])               | 'Matter is disabled on this hub; nothing was unpaired.'
        'Matter off, listed'  | JsonOutput.toJson([enabled: false, devices: [[id: 42]]])            | 'Matter is disabled on this hub; nothing was unpaired.'
    }

    // The hub answers an unpair with an empty 200; a JSON refusal or a page is not that answer.
    def "hub_call_matter unpair the hub refuses after the list check is success:false: #label"() {
        given:
        enableWrite()
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true, devices: [[id: 42, nodeId: '3', name: 'Plug']]]) }
        hubGet.register('/hub/matter/unpair?deviceId=42') { p -> reply }

        when:
        def r = script.toolCallMatter([action: 'unpair', deviceId: '42', confirm: true])

        then:
        hubGet.calls*.key == ['/hub/matterDetails/json', '/hub/matter/unpair?deviceId=42']
        r.success == false
        r.deviceId == '42'
        r.error == error
        r.note.contains("hub_get_radio_details(radio='matter')")
        r.containsKey('response')

        where:
        label            | reply                                                      | error
        'success:false'  | '{"success":false,"message":"Device is busy"}'             | 'The hub did not unpair device 42: Device is busy'
        'an error'       | '{"error":"Matter is not running"}'                        | 'The hub did not unpair device 42: Matter is not running'
        'a login page'   | '<html><body>Login</body></html>'                          | 'The hub did not unpair device 42: <html><body>Login</body></html>'
    }

    def "hub_call_matter unpair reports a thrown hub fault as success:false"() {
        given:
        enableWrite()
        settingsMap.selectedDevices = [new TestDevice(id: 42)]
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true, devices: [[id: 42, nodeId: '3', name: 'Plug']]]) }
        hubGet.register('/hub/matter/unpair?deviceId=42') { p -> throw new FakeHttpException(500) }

        when:
        def r = script.toolCallMatter([action: 'unpair', deviceId: '42', confirm: true])

        then:
        r.success == false
        r.error == "Matter action 'unpair' failed: HTTP 500"
    }

    @spock.lang.Unroll
    def "dispatch: hub_call_matter #action #label (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/matter/reinstall') { p -> '{"success":true}' }
        settingsMap.selectedDevices = [new TestDevice(id: 7)]
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true, devices: [[id: 7, nodeId: '3']]]) }
        hubGet.register('/hub/matter/unpair?deviceId=7') { p -> '' }
        Map leafArgs = [action: action] + (action == 'unpair' ? [deviceId: '7'] : [:]) + (confirm ? [confirm: true] : [:])

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_radio', [tool: 'hub_call_matter', args: leafArgs]) :
            mcpDriver.callTool('hub_call_matter', leafArgs)
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        (response.result.isError == true) == !confirm
        confirm ? inner.success == true : inner.error.startsWith('SAFETY CHECK FAILED')
        hubGet.calls.size() == (confirm ? (action == 'unpair' ? 2 : 1) : 0)

        where:
        action      | label                    | confirm | useGateways
        'reinstall' | 'is refused w/o confirm' | false   | true
        'reinstall' | 'runs with confirm'      | true    | false
        'unpair'    | 'is refused w/o confirm' | false   | false
        'unpair'    | 'runs with confirm'      | true    | true
    }

    // ---- hub_call_destructive_ops target=thread ----

    def "hub_call_destructive_ops thread reset POSTs {} to network/reset and returns the Thread details"() {
        given:
        enableWrite()
        def details = new JsonSlurper().parseText(THREAD_DETAILS)
        def posted = stubThreadPost(details)
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }

        when:
        def r = script.toolCallDestructiveOps([target: 'thread', action: 'reset', confirm: true])

        then:
        posted == [[path: '/hub/thread/network/reset', body: [:]]]
        hubGet.calls*.path == [THREAD_PATH]
        r.success == true
        r.target == 'thread'
        r.response == details
        r.message == 'Thread network reset accepted by the hub.'
        r.note.contains("hub_get_radio_details(radio='thread')")
        r.warning == 'The hub replaces its Thread network with a new one: existing Thread devices must be factory reset and added again.'
    }

    def "hub_call_destructive_ops thread reset refused by the hub is success:false with its text"() {
        given:
        enableWrite()
        stubThreadPost([success: false, error: 'Thread is disabled'])
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }

        when:
        def r = script.toolCallDestructiveOps([target: 'thread', action: 'reset', confirm: true])

        then:
        r.success == false
        r.target == 'thread'
        r.error == 'The hub refused the Thread network reset: Thread is disabled'
        r.note.contains("hub_get_radio_details(radio='thread')")
    }

    def "hub_call_destructive_ops thread reset with #label is success:false"() {
        given:
        enableWrite()
        stubThreadPost(reply)
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }

        when:
        def r = script.toolCallDestructiveOps([target: 'thread', action: 'reset', confirm: true])

        then:
        r.success == false
        r.target == 'thread'
        r.error == expected
        r.outcome == outcome
        r.note.contains("before repeating it")
        r.containsKey('response') == (outcome == null)
        !r.toString().contains('<html')

        where: 'only an explicit refusal is a refusal; no reply or a page leaves the outcome unknown'
        label       | reply                                                                                          | outcome   | expected
        'no reply'  | null                                                                                           | 'unknown' | "The hub's answer to the thread reset was empty."
        'a page'    | [_unparseable: true, message: 'hub returned a non-JSON body from /hub/thread/network/reset: <html>'] | 'unknown' | "The hub's answer to the thread reset was not recognised."
        'a refusal' | [success: false, error: 'Thread is disabled']                                                  | null      | 'The hub refused the Thread network reset: Thread is disabled'
    }

    def "hub_call_destructive_ops thread refuses #label before any hub call"() {
        given:
        def posted = stubThreadPost([success: true])
        enableWrite()

        when:
        script.toolCallDestructiveOps(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        posted.isEmpty()
        hubGet.calls.isEmpty()

        where:
        label                | args                                                               | needle
        'a missing confirm'  | [target: 'thread', action: 'reset']                                | 'SAFETY CHECK FAILED'
        'a firmware action'  | [target: 'thread', action: 'zigbee_firmware', confirm: true]       | /Unknown action 'zigbee_firmware' for target 'thread'. Valid: reset./
    }

    @spock.lang.Unroll
    def "dispatch: hub_call_destructive_ops thread reset #label (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        def posted = stubThreadPost(new JsonSlurper().parseText(THREAD_DETAILS))
        hubGet.register(THREAD_PATH) { p -> THREAD_FORMED }
        Map leafArgs = [target: 'thread', action: 'reset', confirm: confirm]

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_destructive_ops', [tool: 'hub_call_destructive_ops', args: leafArgs]) :
            mcpDriver.callTool('hub_call_destructive_ops', leafArgs)
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        (response.result.isError == true) == !confirm
        confirm ? inner.success == true : inner.error.startsWith('SAFETY CHECK FAILED')
        posted*.path == (confirm ? ['/hub/thread/network/reset'] : [])

        where:
        label                    | confirm | useGateways
        'is refused w/o confirm' | false   | true
        'runs with confirm'      | true    | false
    }

    // ---- Z-Wave legacy stack: failed_node_check and the includeStatus reads ----

    private List stubPostForm(Closure reply) {
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean retry = false ->
            posted << [path, body]; reply.call()
        }
        return posted
    }

    @spock.lang.Unroll
    def "dispatch: hub_call_zwave node_ping POSTs the node on the legacy stack (useGateways=#useGateways, #label)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/zwaveDetails/json') { p -> stack.call() }
        def posted = stubPostForm { [status: 200, data: ''] }
        Map args = [action: 'node_ping', nodeId: '7']

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_radio', [tool: 'hub_call_zwave', args: args]) : mcpDriver.callTool('hub_call_zwave', args)
        def r = mcpDriver.parseInner(response)

        then:
        posted == [['/hub/zwave/pingNode', [zwaveNodeId: '7']]]
        response.result.isError != true
        r.success == true
        r.nodeId == '7'
        r.note.contains('does not say whether the node answered')

        where:
        useGateways | label              | stack
        true        | 'legacy stack'     | { JsonOutput.toJson([zwaveJS: false, nodes: [[nodeId: 7]]]) }
        false       | 'legacy stack'     | { JsonOutput.toJson([zwaveJS: false, nodes: [[nodeId: 7]]]) }
    }

    def "hub_call_zwave node_ping is refused on Z-Wave JS before the request and names node_refresh"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: true, nodes: [[nodeId: 7]]]) }
        def posted = stubPostForm { [status: 200, data: ''] }

        when:
        def r = script.toolCallZwave([action: 'node_ping', nodeId: '7'])

        then:
        posted.isEmpty()
        r.success == false
        r.error == 'node_ping needs the legacy Z-Wave stack; this hub runs Z-Wave JS.'
        r.note.contains("action='node_refresh'")
    }

    @spock.lang.Unroll
    def "hub_call_zwave node_ping reports #label as success:false"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: false, nodes: [[nodeId: 7]]]) }
        stubPostForm(reply)

        when:
        def r = script.toolCallZwave([action: 'node_ping', nodeId: '7'])

        then:
        r.success == false
        r.error.contains(error)
        r.note

        where:
        label            | reply                                                            | error
        'a refusal'      | { [status: 200, data: '{"success":false,"message":"no node"}'] } | 'no node'
        'a hub HTTP 500' | { throw new FakeHttpException(500) }                             | "Z-Wave action 'node_ping' failed: HTTP 500"
    }

    private List stubRawGet(Closure reply) {
        def raw = []
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            raw << path; reply.call(path)
        }
        return raw
    }

    def "hub_call_zwave failed_node_check on the legacy stack accepts the hub's 302 to its Z-Wave page"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false]) }
        def raw = stubRawGet { p -> [status: 302, location: '/hub/zwaveInfo', data: null] }

        when:
        def r = script.toolCallZwave([action: 'failed_node_check'])

        then:
        raw == ['/hub/zwave/failedNodeCheck']
        r.success == true
        r.action == 'failed_node_check'
        r.note.contains('status.failedNodes')
    }

    def "hub_call_zwave failed_node_check is refused on Z-Wave JS before the request"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: true]) }
        def raw = stubRawGet { p -> [status: 302] }

        when:
        def r = script.toolCallZwave([action: 'failed_node_check'])

        then:
        raw.isEmpty()
        r.success == false
        r.error.contains('legacy Z-Wave stack')
        r.note.contains('nodeState')
    }

    def "hub_call_zwave failed_node_check and node_ping with an unreadable stack send nothing: #action"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> throw new FakeHttpException(500) }
        def raw = stubRawGet { p -> [status: 302, location: '/hub/zwaveInfo'] }
        def posted = stubPostForm { [status: 200, data: ''] }

        when:
        def r = script.toolCallZwave(args)

        then:
        raw.isEmpty()
        posted.isEmpty()
        r.success == false
        r.error.startsWith("Could not read the hub's Z-Wave stack and node list, so nothing was sent")
        r.note == "Try again; hub_get_radio_details(radio='zwave') shows whether the radio answers."

        where:
        action              | args
        'failed_node_check' | [action: 'failed_node_check']
        'node_ping'         | [action: 'node_ping', nodeId: '7']
    }

    def "hub_call_zwave failed_node_check on the legacy stack reports a hub 500 as success:false"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: false]) }
        stubRawGet { p -> throw new FakeHttpException(500) }

        when:
        def r = script.toolCallZwave([action: 'failed_node_check'])

        then:
        r.success == false
        r.error == "Z-Wave action 'failed_node_check' failed: HTTP 500"
        r.note.startsWith('failed_node_check needs the legacy Z-Wave stack with the radio enabled')
    }

    // hubInternalGetRaw returns a struct only for 2xx and 3xx; a 4xx or 5xx throws (row above).
    def "hub_call_zwave failed_node_check reports a redirect away from the Z-Wave page as success:false"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: false]) }
        stubRawGet { p -> [status: status, location: location, data: null] }

        when:
        def r = script.toolCallZwave([action: 'failed_node_check'])

        then:
        r.success == false
        r.error == expected
        r.note.contains("hub_get_radio_details(radio='zwave', includeStatus=true)")

        where:
        status | location                      | expected
        302    | '/login?loginRedirect=%2Fhub' | 'The hub did not accept the failed node check (HTTP 302 to /login?loginRedirect=%2Fhub).'
        302    | null                          | 'The hub did not accept the failed node check (HTTP 302).'
    }

    // A client that followed the redirect to the login page answers 200 with that page.
    def "hub_call_zwave failed_node_check reports a 2xx page as not confirmed, without echoing it: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: false]) }
        stubRawGet { p -> [status: status, location: location, data: data] }

        when:
        def r = script.toolCallZwave([action: 'failed_node_check'])

        then:
        r.success == false
        r.error == "The hub did not confirm the failed node check started (HTTP ${status}).".toString()
        r.note.startsWith('Check that the Z-Wave radio is enabled')
        !r.note.contains('Hub Security')
        r.note.contains("hub_get_radio_details(radio='zwave', includeStatus=true)")
        !r.containsKey('response')
        !r.toString().contains('Login')

        where:
        label                 | status | location        | data
        'login page'          | 200    | null            | '<html><body>Login</body></html>'
        'login page, located' | 200    | '/hub/zwaveInfo'| '<html><body>Login</body></html>'
        'empty 204'           | 204    | null            | null
    }

    @spock.lang.Unroll
    def "dispatch: hub_call_zwave failed_node_check routes (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: false]) }
        def raw = stubRawGet { p -> [status: 302, location: '/hub/zwaveInfo'] }

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_radio', [tool: 'hub_call_zwave', args: [action: 'failed_node_check']]) :
            mcpDriver.callTool('hub_call_zwave', [action: 'failed_node_check'])

        then:
        response.error == null
        response.result.isError != true
        mcpDriver.parseInner(response).success == true
        raw == ['/hub/zwave/failedNodeCheck']

        where:
        useGateways << [true, false]
    }

    def "includeStatus on the legacy stack adds failedNodes and backgroundRssi"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false]) }
        hubGet.register('/hub/zwave/getFailedNodes') { p -> '[]' }
        hubGet.register('/hub/zwaveRssi') { p -> '{"Channel1":"-109","Channel2":"-111","Channel3":"-111"}' }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then:
        r.status.failedNodes == []
        r.status.backgroundRssi == [Channel1: '-109', Channel2: '-111', Channel3: '-111']
    }

    def "legacy includeStatus keeps the rest of status when #label"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false]) }
        hubGet.register('/hub/zwave/getFailedNodes') { p -> if (failed instanceof Exception) throw failed; failed }
        hubGet.register('/hub/zwaveRssi') { p -> if (rssi instanceof Exception) throw rssi; rssi }
        hubGet.register('/hub/zigbeeInfo/status') { p -> '{"networkState":"ONLINE"}' }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then:
        r.status.zigbee == [networkState: 'ONLINE']
        r.status.failedNodes == failedOut
        r.status.containsKey('backgroundRssi')
        r.status.backgroundRssi == rssiOut
        !r.status.containsKey('backgroundRssiNote')

        where:
        label                    | failed                      | rssi                         | failedOut                                                           | rssiOut
        'both legacy reads fail' | new FakeHttpException(500)  | new FakeHttpException(500)   | [error: 'Failed to fetch /hub/zwave/getFailedNodes: HTTP 500']      | [error: 'Failed to fetch /hub/zwaveRssi: HTTP 500']
        'other text'             | '[]'                        | 'Not available'              | []                                                                  | 'Not available'
    }

    def "includeStatus passes the hub's No Report text through as backgroundRssi"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false]) }
        hubGet.register('/hub/zwave/getFailedNodes') { p -> '[{"nodeId":5}]' }
        hubGet.register('/hub/zwaveRssi') { p -> 'No Report' }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then:
        r.status.failedNodes == [[nodeId: 5]]
        r.status.backgroundRssi == 'No Report'
        !r.status.containsKey('backgroundRssiNote')
    }

    def "includeStatus on Z-Wave JS makes neither legacy call"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: true]) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then:
        !r.status.containsKey('failedNodes')
        !r.status.containsKey('backgroundRssi')
        !r.status.containsKey('backgroundRssiNote')
        !hubGet.calls.any { it.path in ['/hub/zwave/getFailedNodes', '/hub/zwaveRssi'] }
    }

    // ---- Fuzz findings on a legacy-stack hub (2.5.3.158) ----

    // hub_call_zwave actions that send a JSON body (hubInternalPostJson); the rest send GETs, forms or bare POSTs.
    private static final List JSON_POST_ACTIONS = ['grant_keys', 'grant_code', 'node_replace']

    // Every write route the radio tools send, stubbed with one reply: GETs, form POSTs, JSON POSTs and bare POSTs.
    private List stubAllRadioWrites(String reply) {
        def posts = []
        ['/hub/zwaveRepair2', '/hub/zwaveCancelRepair', '/hub/zwaveNodeRepair2', '/hub/startZwaveJoin', '/hub/stopJoin',
         '/hub/zwaveExclude', '/hub/stopZWaveExclude', '/hub/zwaveNodeDetailGet', '/hub/zwave2/startAntennaTest',
         '/hub/zwave2/antennaTestContinue', '/hub/rebootZigbeeRadio', '/hub/rebuildZigbeeNetwork', '/hub/matter/enable/true',
         '/hub/matter/enable/false', '/hub/matter/openPairingWindow'].each { path -> hubGet.register(path) { p -> reply } }
        // The pre-reads: a legacy-stack hub listing nodes 5 and 7, and Zigbee on with reboot and rebuild offered.
        zwaveNodes(false, [5, 7])
        zigbeeDetails()
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean retry = false -> posts << path; [data: reply] }
        // As the real helper answers: parsed JSON, null for an empty body, and an _unparseable map for any other text.
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << path
            if (!reply) return null
            reply.startsWith('{') ? new JsonSlurper().parseText(reply) :
                [_unparseable: true, message: "hub returned a non-JSON body from ${path}: ${reply}".toString()]
        }
        script.metaClass.hubInternalPost = { String path, Map body = null, int t = 30, boolean r = false -> posts << path; reply }
        return posts
    }

    @spock.lang.Unroll
    def "#method #action reads the hub's reply: #label"() {
        given:
        enableWrite()
        stubAllRadioWrites(reply)

        when:
        def r = script."${method}"([action: action] + args)

        then:
        if (label == 'a refusal') {
            assert r.success == false
            assert r.error == "The hub refused ${action}: x".toString()
            assert r.note.endsWith('before repeating it.')
            assert r.response == [success: false, message: 'x']
            assert r.nodeId == args.nodeId?.toString()
        } else if (action in JSON_POST_ACTIONS) {
            // These routes go through hubInternalPostJson, which turns a text body into _unparseable: a refusal.
            assert r.success == false
            assert r.error.startsWith("The hub refused ${action}: ".toString())
            assert r.response._unparseable == true
        } else {
            assert r.success == true
            assert r.response == 'OK'
            assert !r.message.contains('started for node')
        }

        where:
        [row, label, reply] << [[
            ['toolCallZwave', 'repair_start', [:]],
            ['toolCallZwave', 'repair_cancel', [:]],
            ['toolCallZwave', 'repair_node', [nodeId: '5']],
            ['toolCallZwave', 'inclusion_start', [:]],
            ['toolCallZwave', 'inclusion_stop', [:]],
            ['toolCallZwave', 'grant_keys', [securityKeys: [S2Authenticated: true]]],
            ['toolCallZwave', 'grant_code', [securityCode: [accept: true, securityCode: '12345']]],
            ['toolCallZwave', 'exclusion_stop', [:]],
            ['toolCallZwave', 'node_refresh', [nodeId: '5']],
            ['toolCallZwave', 'node_rediscover', [nodeId: '5']],
            ['toolCallZwave', 'node_reinitialize', [nodeId: '5']],
            ['toolCallZwave', 'refresh_stats', [:]],
            ['toolCallZwave', 'node_replace', [nodeId: '5']],
            ['toolCallZwave', 'node_replace_stop', [:]],
            ['toolCallZwave', 'node_remove', [nodeId: '5', confirm: true]],
            ['toolCallZwave', 'antenna_test_start', [nodeId: '5']],
            ['toolCallZwave', 'antenna_test_continue', [:]],
            ['toolCallMatter', 'enable', [:]],
            ['toolCallMatter', 'disable', [confirm: true]],
            ['toolCallMatter', 'open_pairing_window', [nodeId: '3']]
        ], [['a refusal', '{"success":false,"message":"x"}'], ['a text OK', 'OK']]].combinations().collect { it[0] + it[1] }.collect { [it[0..2], it[3], it[4]] }
        method = row[0]
        action = row[1]
        args = row[2]
    }

    def "a refusal that carries only an error is read as one too"() {
        given:
        stubAllRadioWrites('{"error":"radio busy"}')

        when:
        def r = script.toolCallZwave([action: 'repair_cancel'])

        then:
        r.success == false
        r.error == 'The hub refused repair_cancel: radio busy'
        r.note == "Read hub_get_radio_details(radio='zwave', includeStatus=true) before repeating it."
    }

    def "per-node success messages say requested, not done"() {
        given:
        stubAllRadioWrites('')

        expect:
        script.toolCallZwave([action: 'node_refresh', nodeId: '7']).message == 'Status refresh requested for node 7.'
        script.toolCallZwave([action: 'repair_node', nodeId: '7']).message == 'Per-node Z-Wave repair requested for node 7.'
        script.toolCallZwave([action: 'node_replace', nodeId: '7']).message == 'Node replace requested for node 7.'
    }

    // The other Z-Wave JS actions are sent: the legacy hub refuses them itself.
    @spock.lang.Unroll
    def "hub_call_zwave #action is refused on the legacy stack before anything is sent"() {
        given:
        enableWrite()
        def posts = stubAllRadioWrites('Done')
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false, nodes: []]) }
        hubGet.register('/hub/zwave2/reinterview') { p -> 'Done' }
        def fetched = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> fetched << path; [status: 200, bytes: new byte[1]] }
        script.metaClass._fetchCappedBackup = { String u, long cap -> fetched << u; [bytes: new byte[1]] }

        when:
        def r = script.toolCallZwave([action: action] + args)

        then:
        r.success == false
        r.action == action
        r.error == "${action} needs the Z-Wave JS stack; this hub runs the legacy stack.".toString()
        r.note.startsWith('Nothing was sent.')
        r.note.contains('hub_set_zwave(zwaveJs=true)')
        r.note.contains("node_rediscover") == (action == 'reinterview')
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
        posts.isEmpty()
        fetched.isEmpty()

        where:
        action                  | args
        'reinterview'           | [nodeId: '5']
    }

    def "local_backup_import refuses a URL at this hub before reading the stack"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false, nodes: []]) }

        when:
        script.toolCallZwave([action: 'local_backup_import', backupUrl: 'http://127.0.0.1:8080/hub/zwave2/enable', confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('points at this hub')
        hubGet.calls.isEmpty()
    }

    def "hub_call_zwave reinterview on Z-Wave JS still sends the request"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: true, nodes: [[nodeId: 5]]]) }
        hubGet.register('/hub/zwave2/reinterview') { p -> '' }

        when:
        def r = script.toolCallZwave([action: 'reinterview', nodeId: '5'])

        then:
        r.success == true
        r.message == 'Z-Wave JS re-interview requested for node 5.'
        hubGet.calls*.key == ['/hub/zwaveDetails/json', '/hub/zwave2/reinterview?node=5']
    }

    @spock.lang.Unroll
    def "hub_call_zwave #action refuses a nodeId that is not a decimal node number before any hub call"() {
        given:
        def posts = stubAllRadioWrites('OK')

        when:
        script.toolCallZwave([action: action, nodeId: 'abc'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == 'nodeId must be a decimal Z-Wave node number, got \'abc\'.'
        hubGet.calls.isEmpty()
        posts.isEmpty()

        where:
        action << ['repair_node', 'node_refresh', 'node_rediscover', 'node_reinitialize', 'node_remove', 'node_replace',
                   'antenna_test_start', 'reinterview', 'link_test_start', 'link_test_stop', 'cc_command']
    }

    def "an echoed argument is cut to 40 characters"() {
        when:
        script.toolCallZwave([action: 'node_refresh', nodeId: '7' * 30 + 'x' * 30])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "nodeId must be a decimal Z-Wave node number, got '${'7' * 30 + 'x' * 10}\u2026'.".toString()
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "hub_get_radio_details refuses #flag sent as #value before any hub call"() {
        when:
        script.toolGetRadioDetails([(flag): value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "${flag} must be a boolean (true or false), got: '${value}'".toString()
        hubGet.calls.isEmpty()

        where:
        [flag, value] << [['includeTopology', 'includeStatus', 'includeLogs', 'includeChannelScan', 'includeSmartStart',
                           'includeFirmware'], ['false', 'yes']].combinations()
    }

    def "hub_get_radio_details refuses a Z-Wave nodeId that is not a node number before any hub call"() {
        when:
        script.toolGetRadioDetails([radio: 'zwave', nodeId: 'abc'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == 'nodeId must be a decimal Z-Wave node number, got \'abc\'.'
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "hub_get_radio_details reads node #nodeId against the hub's node list"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false, nodes: [[nodeId: 1], [nodeId: 5]]]) }
        hubGet.register('/hub/zwave2/getNodeState') { p -> 'Done' }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', nodeId: nodeId])

        then:
        r.containsKey('nodeState') == listed
        r.nodeError == (listed ? null : "Z-Wave node ${nodeId} is not on this hub: zwaveData.nodes does not list it.".toString())
        hubGet.calls.any { it.path == '/hub/zwave2/getNodeState' } == listed

        where:
        nodeId | listed
        '5'    | true
        '005'  | true
        '9'    | false
    }

    def "hub_set_zigbee checks channel and powerLevel against the hub's own lists"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([channel: 20, channels: (11..26).toList(), powerLevel: 8, powerLevels: [4, 8, 12, 16, 20]]) }
        hubGet.register('/hub/zigbee/updateChannelAndPower') { p -> 'ok' }

        when:
        def badChannel = script.toolSetZigbee([channel: 27, powerLevel: 8])
        def badPower = script.toolSetZigbee([channel: 20, powerLevel: 9])

        then:
        badChannel.success == false
        badChannel.error == 'The hub does not offer channel 27; it accepts 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26.'
        badChannel.note.startsWith('Nothing was sent.')
        badPower.success == false
        badPower.error == 'The hub does not offer powerLevel 9; it accepts 4, 8, 12, 16, 20.'
        !hubGet.calls.any { it.path == '/hub/zigbee/updateChannelAndPower' }

        when:
        def ok = script.toolSetZigbee([channel: 25, powerLevel: 12])

        then:
        ok.success == true
        hubGet.calls*.key.contains('/hub/zigbee/updateChannelAndPower?channel=25&powerLevel=12')
    }

    def "hub_set_zigbee refuses channel and powerLevel, sending nothing, when the hub's lists cannot be read"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> throw new FakeHttpException(500) }
        hubGet.register('/hub/zigbee/updateChannelAndPower') { p -> 'ok' }

        when:
        def r = script.toolSetZigbee([channel: 27, powerLevel: 9])

        then:
        r.success == false
        r.error.startsWith("The hub's Zigbee channel and power lists could not be read: ")
        r.note.startsWith('Nothing was sent.')
        !hubGet.calls.any { it.path == '/hub/zigbee/updateChannelAndPower' }
    }

    def "hub_set_zigbee sends channel and powerLevel unchecked when the hub's lists are empty"() {
        given:
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([channel: 20, channels: [], powerLevels: []]) }
        hubGet.register('/hub/zigbee/updateChannelAndPower') { p -> 'ok' }

        when:
        def r = script.toolSetZigbee([channel: 27, powerLevel: 9])

        then:
        r.success == true
        hubGet.calls*.key.contains('/hub/zigbee/updateChannelAndPower?channel=27&powerLevel=9')
    }

    @spock.lang.Unroll
    def "hub_set_zigbee refuses #label before any hub call"() {
        when:
        script.toolSetZigbee(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == expected
        hubGet.calls.isEmpty()

        where:
        label            | args                                | expected
        'text channel'   | [channel: '20', powerLevel: 8]      | 'channel must be a whole number, got: \'20\''
        'decimal power'  | [channel: 20, powerLevel: 8.5]      | 'powerLevel must be a whole number, got: 8.5'
    }

    @spock.lang.Unroll
    def "hub_set_zwave refuses #label before any hub call"() {
        when:
        script.toolSetZwave(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == expected
        hubGet.calls.isEmpty()

        where:
        label                   | args                       | expected
        'channel 2'             | [longRangeChannel: 2]      | 'longRangeChannel must be 255 (Auto), 0 (Channel A) or 1 (Channel B), got: 2'
        'channel as text'       | [longRangeChannel: '1']    | 'longRangeChannel must be 255 (Auto), 0 (Channel A) or 1 (Channel B), got: \'1\''
    }

    @spock.lang.Unroll
    def "hub_call_matter #action takes nodeId 0 as a value, not a missing one"() {
        given:
        hubGet.register(path) { p -> '{"success":true}' }

        when:
        def r = script.toolCallMatter([action: action, nodeId: 0])

        then:
        r.success == true
        r.nodeId == '0'
        hubGet.calls*.key == [key]

        where:
        action                | path                             | key
        'cancel_pair'         | '/hub/matter/cancelPair'         | '/hub/matter/cancelPair?nodeId=0'
        'open_pairing_window' | '/hub/matter/openPairingWindow'  | '/hub/matter/openPairingWindow?node=0'
    }

    def "hub_call_matter refuses a nodeId that is not a Matter node id before any hub call"() {
        when:
        script.toolCallMatter([action: 'open_pairing_window', nodeId: 'a b'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == 'nodeId must be the Matter node id the hub reports (letters, digits, - or _), got \'a b\'.'
        hubGet.calls.isEmpty()
    }

    // ---- The hub's own answers and flags decide (maintainer review, round 19) ----

    @spock.lang.Unroll
    def "hub_call_zigbee rebuild_network succeeds only on the hub's done: #answer"() {
        given:
        zigbeeDetails()
        hubGet.register('/hub/rebuildZigbeeNetwork') { p -> answer }

        when:
        def r = script.toolCallZigbee([action: 'rebuild_network'])

        then:
        r.success == ok
        ok || r.error == "The hub did not start the Zigbee rebuild: ${answer}"

        where:
        answer                   | ok
        'done'                   | true
        'cannot rebuild network' | false
    }

    @spock.lang.Unroll
    def "hub_call_zigbee #action is refused before it is sent when #why"() {
        given:
        enableWrite()
        zigbeeDetails(details)

        when:
        def r = script.toolCallZigbee([action: action, confirm: true])

        then:
        r.success == false
        r.error == "${action} not sent: ${error}."
        hubGet.calls*.path == ['/hub/zigbeeDetails/json']

        where:
        action                    | details              | why                 | error
        'radio_reboot'            | [enabled: false]     | 'Zigbee is off'     | 'Zigbee is disabled'
        'rebuild_network'         | [enabled: false]     | 'Zigbee is off'     | 'Zigbee is disabled'
        'clear_trust_center_keys' | [enabled: false]     | 'Zigbee is off'     | 'Zigbee is disabled'
        'radio_reboot'            | [showReboot: false]  | 'showReboot false'  | 'the hub does not offer it now (showReboot is false)'
        'rebuild_network'         | [showRebuild: false] | 'showRebuild false' | 'the hub does not offer it now (showRebuild is false)'
    }

    def "hub_call_zigbee refuses when the Zigbee details cannot be read"() {
        when:
        def r = script.toolCallZigbee([action: 'radio_reboot'])

        then:
        r.success == false
        r.error.startsWith('radio_reboot not sent: the Zigbee details could not be read')
        !hubGet.calls.any { it.path == '/hub/rebootZigbeeRadio' }
    }

    @spock.lang.Unroll
    def "hub_call_zwave #action refuses node 99, which the hub does not list, before anything is sent"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: js, nodes: [[nodeId: 1], [nodeId: 5]]]) }
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean retry = false -> posted << path; [data: 'ok'] }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posted << path; [success: true] }

        when:
        def r = script.toolCallZwave([action: action, nodeId: '99', confirm: true] + extra)

        then:
        r.success == false
        r.error == 'Z-Wave node 99 is not on this hub: zwaveData.nodes does not list it.'
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
        posted.isEmpty()

        where:
        action               | js    | extra
        'repair_node'        | false | [:]
        'node_remove'        | false | [:]
        'node_reinitialize'  | false | [:]
        'node_refresh'       | true  | [:]
        'node_replace'       | false | [:]
        'reinterview'        | true  | [:]
        'link_test_stop'     | true  | [:]
        'antenna_test_start' | false | [:]
    }

    // A details read past its time limit must not let the action through: the legacy hub answers
    // reinterview with Done, which would read as success.
    def "hub_call_zwave reinterview is not sent when the stack read times out"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> throw new java.net.SocketTimeoutException('Read timed out') }
        hubGet.register('/hub/zwave2/reinterview') { p -> 'Done' }

        when:
        def r = script.toolCallZwave([action: 'reinterview', nodeId: '5'])

        then:
        r.success == false
        r.error == "Could not read the hub's Z-Wave stack and node list, so nothing was sent: Failed to fetch /hub/zwaveDetails/json: Read timed out"
        r.note.startsWith('Try again')
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
    }

    def "hub_call_zwave refuses a node action when the Z-Wave details cannot be read"() {
        when:
        def r = script.toolCallZwave([action: 'repair_node', nodeId: '5'])

        then:
        r.success == false
        r.error.startsWith("Could not read the hub's Z-Wave stack and node list, so nothing was sent")
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
    }

    @spock.lang.Unroll
    def "hub_call_zwave #action is refused on Z-Wave JS, where it changes nothing"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: true, nodes: [[nodeId: 5]]]) }
        boolean posted = false
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean retry = false -> posted = true; [data: 'ok'] }

        when:
        def r = script.toolCallZwave([action: action] + (node ? [nodeId: '5'] : [:]))

        then:
        r.success == false
        r.error == "${action} needs the legacy Z-Wave stack; this hub runs Z-Wave JS."
        hubGet.calls*.path == ['/hub/zwaveDetails/json']
        !posted

        where:
        action              | node
        'node_rediscover'   | true
        'node_reinitialize' | true
        'refresh_stats'     | false
    }

    @spock.lang.Unroll
    def "hub_call_zwave #action is sent on the legacy stack and the hub's own refusal is passed on"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: false, nodes: [[nodeId: 5]]]) }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            [success: false, message: reason]
        }
        script.metaClass.hubInternalPost = { String path, Map body = null, int t = 30, boolean r = false ->
            JsonOutput.toJson([success: false, message: reason])
        }

        when:
        def r = script.toolCallZwave([action: action, confirm: true] + extra)

        then:
        r.success == false
        r.error.contains(reason)

        where:
        action                | extra                                                    | reason
        'link_test_start'     | [nodeId: '5']                                            | 'Z-Wave JS is not enabled'
        'cc_command'          | [nodeId: '5', cc: [commandClass: 37, methodName: 'get']] | 'Z-Wave JS is not enabled'
        'local_backup_create' | [:]                                                      | 'Z-Wave local backup requires Backup Plus'
    }

    def "hub_call_zwave exclusion_start reports no exclusion while the hub answers excluding false"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveExclude?ensureStarted=true') { p -> '{"excluding":false}' }

        when:
        def r = script.toolCallZwave([action: 'exclusion_start', confirm: true])

        then:
        r.success == false
        r.error == 'The hub did not start exclusion: it answered excluding false'
        r.note.contains('inclusion_stop')
    }

    def "hub_call_zwave exclusion_start succeeds when the hub answers excluding true"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveExclude?ensureStarted=true') { p -> '{"excluding":true}' }

        when:
        def r = script.toolCallZwave([action: 'exclusion_start', confirm: true])

        then:
        r.success == true
        hubGet.calls*.key == ['/hub/zwaveExclude?ensureStarted=true']
    }

    def "hub_call_zwave grant_keys sends accept true with the keys, and a caller's accept false declines"() {
        given:
        def bodies = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> bodies << new JsonSlurper().parseText(body); [success: true] }

        when:
        script.toolCallZwave([action: 'grant_keys', securityKeys: [S2AccessControl: true, S2Authenticated: true]])
        script.toolCallZwave([action: 'grant_keys', securityKeys: [accept: false]])

        then:
        bodies[0] == [accept: true, S2AccessControl: true, S2Authenticated: true]
        bodies[1] == [accept: false]
    }

    def "hub_set_zwave longRangeChannel resends the hub's current region"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, region: 'EU', secureJoin: 1, longRangeChannel: 255]) }
        hubGet.register('/hub/zwaveDetails/update?enabled=true&region=EU&secureJoin=1&longRangeChannel=0') { p -> 'ok' }

        when:
        def r = script.toolSetZwave([longRangeChannel: 0])

        then:
        r.success == true
        r.region == 'EU'
        r.longRangeChannel == 0
    }

    @spock.lang.Unroll
    def "hub_call_matter #action returns the hub's rebootRequired: #reboot"() {
        given:
        enableWrite()
        hubGet.register("/hub/matter/enable/${action == 'enable'}".toString()) { p -> '{"success":true}' }
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([available: true, enabled: action == 'enable', rebootRequired: reboot]) }

        when:
        def r = script.toolCallMatter([action: action, confirm: true])

        then:
        r.success == true
        r.rebootRequired == reboot
        !r.containsKey('warning')
        (r.note != null) == reboot

        where:
        action    | reboot
        'enable'  | false
        'disable' | false
        'enable'  | true
    }

    def "hub_call_matter thread_network_create is refused while the hub already has a network"() {
        given:
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS.replace('"borderRouterDatasetConfigured":false', '"borderRouterDatasetConfigured":true').replace('"threadChannel":null', '"threadChannel":25') }

        when:
        def r = script.toolCallMatter([action: 'thread_network_create', channel: 20])

        then:
        r.success == false
        r.error == 'thread_network_create not sent: this hub already has a Thread network (borderRouterDatasetConfigured is true, channel 25).'
        hubGet.calls*.path == [THREAD_PATH]
    }

    def "hub_call_matter thread_network_detach is refused while the hub offers only a reset"() {
        given:
        enableWrite()
        hubGet.register(THREAD_PATH) { p -> THREAD_DETAILS.replace('"borderRouterDatasetConfigured":false', '"borderRouterDatasetConfigured":true').replace('"threadNetworkResetWarningRequired":false', '"threadNetworkResetWarningRequired":true') }
        boolean posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posted = true; [success: true] }

        when:
        def r = script.toolCallMatter([action: 'thread_network_detach', confirm: true])

        then:
        r.success == false
        r.error.contains('Reset will create a new Thread network')
        !posted
    }

    @spock.lang.Unroll
    def "the Thread reset is refused before it is sent when #why"() {
        given:
        enableWrite()
        hubGet.register(THREAD_PATH) { p -> details }
        boolean posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posted = true; [success: true] }

        when:
        def r = script.toolCallDestructiveOps([target: 'thread', action: 'reset', confirm: true])

        then:
        r.success == false
        r.error == "Not sent: ${error}. Nothing was changed."
        !posted

        where:
        why                         | details                                                                                                         | error
        'the border router is off'  | THREAD_DETAILS                                                                                                  | 'the Thread border router is not running (otbrRunning is false)'
        'no network is configured'  | THREAD_DETAILS.replace('"otbrRunning":false', '"otbrRunning":true')                                             | 'this hub has no Thread network (borderRouterDatasetConfigured is false)'
    }

    def "a Zigbee restart that fails after a successful flash says the firmware was updated"() {
        given:
        enableWrite()
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, firmwareUpdateAvailable: true, firmwareUpdateInProgress: false]) }
        hubGet.register('/hub/zigbee/enable/false') { p -> '{"success":true}' }
        hubGet.register('/hub/zigbee/updateFirmware/latest') { p -> '{"success":true}' }
        hubGet.register('/hub/zigbee/enable/true') { p -> throw new java.net.SocketTimeoutException('Read timed out') }
        script.metaClass.pauseExecution = { long ms -> }

        when:
        def r = script.toolCallDestructiveOps([target: 'zigbee', action: 'zigbee_firmware', confirm: true])

        then:
        r.success == false
        r.firmwareUpdated == true
        r.error.startsWith('The Zigbee firmware was updated, but starting Zigbee again failed')
        r.note.contains('hub_set_zigbee(enabled=true)')
    }

    // ---- hub_call_zigbee pairing ----

    // GET /hub/searchZigbeeDevices/<mode>, as the hub's Add Device page reads it.
    static final String ZB_SEARCH = '{"deviceMap":{"0x1A2B":{"id":"77","name":"Motion"}},"initMap":{"0x3C4D":"Initializing"},"reconfiguredDevices":[]}'

    @spock.lang.Unroll
    def "hub_call_zigbee #action GETs searchZigbeeDevices in #mode and returns what has joined"() {
        given:
        zigbeeDetails()
        hubGet.register("/hub/searchZigbeeDevices/${mode}".toString()) { p -> ZB_SEARCH }

        when:
        def r = script.toolCallZigbee([action: action, confirm: confirm] + (sent ? [pairingMode: sent] : [:]))

        then:
        hubGet.calls*.key == ['/hub/zigbeeDetails/json', "/hub/searchZigbeeDevices/${mode}".toString()]
        r.success == true
        r.pairingMode == mode
        r.devices == ['0x1A2B': [id: '77', name: 'Motion']]
        r.joining == ['0x3C4D': 'Initializing']
        r.reconfiguredDevices == []
        r.note.contains("action='pairing_stop'")

        where:
        action           | sent            | confirm | mode
        'pairing_start'  | null            | null    | 'REGULAR'
        'pairing_start'  | 'IRIS_V1'       | null    | 'IRIS_V1'
        'pairing_start'  | 'STRICT_Z3'     | true    | 'STRICT_Z3'
        'pairing_start'  | 'KEYS_IN_CLEAR' | true    | 'KEYS_IN_CLEAR'
        'pairing_status' | null            | null    | 'REGULAR'
        'pairing_status' | 'STRICT_Z3'     | null    | 'STRICT_Z3'
    }

    @spock.lang.Unroll
    def "hub_call_zigbee pairing refuses #label before any hub call"() {
        when:
        script.toolCallZigbee(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith(msg)
        hubGet.calls.isEmpty()

        where:
        label                        | args                                                              | msg
        'STRICT_Z3 without confirm'  | [action: 'pairing_start', pairingMode: 'STRICT_Z3']               | 'pairingMode STRICT_Z3 needs confirm=true'
        'KEYS_IN_CLEAR, confirm off' | [action: 'pairing_start', pairingMode: 'KEYS_IN_CLEAR', confirm: false] | 'pairingMode KEYS_IN_CLEAR needs confirm=true'
        'a mode with a slash'        | [action: 'pairing_start', pairingMode: 'REGULAR/../x']            | 'pairingMode must be REGULAR, STRICT_Z3, KEYS_IN_CLEAR or IRIS_V1'
        'a lower-case mode'          | [action: 'pairing_status', pairingMode: 'regular']                | 'pairingMode must be REGULAR'
        'a mode on another action'   | [action: 'pairing_stop', pairingMode: 'REGULAR']                  | 'pairingMode applies only to pairing_start and pairing_status.'
        'a mode on radio_reboot'     | [action: 'radio_reboot', pairingMode: 'REGULAR']                  | 'pairingMode applies only to pairing_start and pairing_status.'
        'confirm as text'            | [action: 'pairing_start', pairingMode: 'STRICT_Z3', confirm: 'true'] | 'confirm must be true or false'
    }

    @spock.lang.Unroll
    def "hub_call_zigbee pairing_start is success:false when the hub #label"() {
        given:
        zigbeeDetails(over)
        hubGet.register('/hub/searchZigbeeDevices/REGULAR') { p -> reply }

        when:
        def r = script.toolCallZigbee([action: 'pairing_start'])

        then:
        r.success == false
        r.error.startsWith(err)
        sent == hubGet.calls.any { it.key == '/hub/searchZigbeeDevices/REGULAR' }

        where:
        label                   | over             | reply                                       | sent  | err
        'has Zigbee off'        | [enabled: false] | ZB_SEARCH                                   | false | 'pairing_start not sent: Zigbee is disabled.'
        'refuses it'            | [:]              | '{"success":false,"message":"radio busy"}'  | true  | 'The hub did not answer with the pairing state: radio busy'
        'answers without a map' | [:]              | '{"status":"ok"}'                           | true  | 'The hub did not answer with the pairing state'
        'answers text'          | [:]              | 'error'                                     | true  | 'The hub did not answer with the pairing state: error'
    }

    @spock.lang.Unroll
    def "hub_call_zigbee pairing_stop GETs stopJoin with no pre-read and succeeds only on status success: #label"() {
        given:
        hubGet.register('/hub/stopJoin') { p -> reply }

        when:
        def r = script.toolCallZigbee([action: 'pairing_stop'])

        then:
        hubGet.calls*.key == ['/hub/stopJoin']
        r.success == ok
        ok ? r.message == 'Pairing stopped.' : r.error.startsWith('The hub did not stop pairing')

        where:
        label      | reply                    | ok
        'success'  | '{"status":"success"}'   | true
        'failed'   | '{"status":"failed"}'    | false
        'text OK'  | 'OK'                     | false
    }

    def "dispatch: hub_call_zigbee pairing_start STRICT_Z3 without confirm is refused through the gateway"() {
        given:
        settingsMap.enableWrite = true

        when:
        def response = mcpDriver.callTool('hub_manage_radio', [tool: 'hub_call_zigbee', args: [action: 'pairing_start', pairingMode: 'STRICT_Z3']])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('needs confirm=true')
        hubGet.calls.isEmpty()
    }

    // ---- hub_call_zwave SmartStart add/edit and radio reboot ----

    private Map captureJsonPosts(Map reply = [status: 'success']) {
        Map posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posted[path] = new JsonSlurper().parseText(body); reply
        }
        return posted
    }

    static final String SS_LIST = '{"items":[{"dsk":"11111-22222","nodeName":"Porch","nodeLocation":"Front","grantKeys":2,"bootMode":2}]}'

    def "hub_call_zwave smartstart_add with a QR code POSTs it to /add, as the SmartStart page does"() {
        given:
        def posted = captureJsonPosts()

        when:
        def r = script.toolCallZwave([action: 'smartstart_add', smartStart: [qrCode: ' 900132782003515253545541424C4E ', nodeName: 'Lock']])

        then:
        posted == ['/mobileapi/zwave/smartstart/add': [nodeQRcode: '900132782003515253545541424C4E', nodeName: 'Lock', nodeLocation: '']]
        r.success == true
        r.message == 'SmartStart entry added from the QR code.'
        hubGet.calls.isEmpty()
    }

    def "hub_call_zwave smartstart_add with a DSK POSTs to /edit with the page's defaults"() {
        given:
        def posted = captureJsonPosts()

        when:
        def r = script.toolCallZwave([action: 'smartstart_add', nodeDsk: '33333-44444', smartStart: [grantKeys: 3]])

        then:
        posted == ['/mobileapi/zwave/smartstart/edit': [nodeDSK: '33333-44444', nodeName: '', nodeLocation: '', grantKeys: 3, bootMode: 1]]
        r.success == true
        r.message == 'SmartStart entry added from the DSK.'
        r.sent.bootMode == 1
        hubGet.calls.isEmpty()
    }

    def "hub_call_zwave smartstart_edit reads the list and changes only the fields given"() {
        given:
        hubGet.register('/mobileapi/zwave/smartstart/list') { p -> SS_LIST }
        def posted = captureJsonPosts()

        when:
        def r = script.toolCallZwave([action: 'smartstart_edit', nodeDsk: '11111-22222', smartStart: [nodeName: 'Back porch']])

        then:
        hubGet.calls*.path == ['/mobileapi/zwave/smartstart/list']
        posted == ['/mobileapi/zwave/smartstart/edit': [nodeDSK: '11111-22222', nodeName: 'Back porch', nodeLocation: 'Front', grantKeys: 2, bootMode: 2]]
        r.success == true
        r.message == 'SmartStart entry saved.'
    }

    @spock.lang.Unroll
    def "hub_call_zwave smartstart_edit sends nothing when #label"() {
        given:
        hubGet.register('/mobileapi/zwave/smartstart/list') { p -> list }
        boolean posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posted = true; [status: 'success'] }

        when:
        def r = script.toolCallZwave([action: 'smartstart_edit', nodeDsk: '99999-00000', smartStart: [nodeName: 'X']])

        then:
        r.success == false
        r.error.startsWith(err)
        !posted

        where:
        label                     | list          | err
        'no entry has the DSK'    | SS_LIST       | 'No SmartStart entry has this DSK; nothing was sent.'
        'the list is not JSON'    | '<html>'      | 'Could not read the SmartStart list, so nothing was sent'
        'the list has no items'   | '{"x":1}'     | 'Could not read the SmartStart list, so nothing was sent'
    }

    @spock.lang.Unroll
    def "hub_call_zwave #action refuses #label before any hub call"() {
        given:
        boolean posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posted = true; [status: 'success'] }

        when:
        script.toolCallZwave([action: action] + args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith(msg)
        !posted
        hubGet.calls.isEmpty()

        where:
        action           | label                   | args                                                              | msg
        'smartstart_add' | 'neither QR nor DSK'    | [smartStart: [nodeName: 'X']]                                     | 'smartstart_add takes either smartStart.qrCode'
        'smartstart_add' | 'both QR and DSK'       | [nodeDsk: '1-2', smartStart: [qrCode: '90']]                      | 'smartstart_add takes either smartStart.qrCode (the device\'s SmartStart QR code text) or nodeDsk (its DSK), not both.'
        'smartstart_add' | 'keys with a QR code'   | [smartStart: [qrCode: '90', grantKeys: 1]]                        | 'grantKeys and bootMode go with nodeDsk'
        'smartstart_add' | 'an unknown key'        | [nodeDsk: '1-2', smartStart: [name: 'X']]                         | 'Unknown smartStart field(s): name.'
        'smartstart_add' | 'grantKeys as text'     | [nodeDsk: '1-2', smartStart: [grantKeys: 'S2']]                   | 'smartStart.grantKeys'
        'smartstart_edit'| 'no DSK'                | [smartStart: [nodeName: 'X']]                                     | 'smartstart_edit requires nodeDsk'
        'smartstart_edit'| 'a QR code'             | [nodeDsk: '1-2', smartStart: [qrCode: '90']]                      | 'smartstart_edit takes nodeDsk, not smartStart.qrCode.'
        'smartstart_edit'| 'smartStart not a map'  | [nodeDsk: '1-2', smartStart: 'Porch']                             | 'smartStart must be'
    }

    def "hub_call_zwave smartstart_add passes the hub's failed status on as success:false"() {
        given:
        captureJsonPosts([status: 'failed', message: 'Invalid QR code'])

        when:
        def r = script.toolCallZwave([action: 'smartstart_add', smartStart: [qrCode: '90']])

        then:
        r.success == false
        r.error == 'The hub did not save the SmartStart change: Invalid QR code'
    }

    @spock.lang.Unroll
    def "hub_call_zwave radio_reboot: #label"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> details }
        hubGet.register('/hub/zwave/rebootRadio') { p -> reply }

        when:
        def r = script.toolCallZwave([action: 'radio_reboot'])

        then:
        hubGet.calls*.key == paths
        r.success == ok
        ok ? r.message == 'Z-Wave radio reboot requested.' : r.error == err

        where:
        label                                 | details                              | reply                                                         | ok    | err                                                                                                   | paths
        'supported, the hub reboots it'       | '{"supportsRadioReboot":true}'       | '{"success":true}'                                            | true  | null                                                                                                  | ['/hub/zwaveDetails/json', '/hub/zwave/rebootRadio']
        'supported, the hub says unsupported' | '{"supportsRadioReboot":true}'       | '{"success":false,"message":"Radio reboot is unsupported."}'  | false | 'The hub did not reboot the Z-Wave radio: Radio reboot is unsupported.'                               | ['/hub/zwaveDetails/json', '/hub/zwave/rebootRadio']
        'supported, a text answer'            | '{"supportsRadioReboot":true}'       | 'OK'                                                          | false | 'The hub did not reboot the Z-Wave radio: OK'                                                         | ['/hub/zwaveDetails/json', '/hub/zwave/rebootRadio']
        'not supported (live: software hub)'  | '{"supportsRadioReboot":false}'      | '{"success":true}'                                            | false | "radio_reboot not sent: this hub's Z-Wave radio does not support a reboot (supportsRadioReboot is false)." | ['/hub/zwaveDetails/json']
        'the details lack the flag'           | '{"enabled":true}'                   | '{"success":true}'                                            | false | "radio_reboot not sent: this hub's Z-Wave radio does not support a reboot (supportsRadioReboot is null)."  | ['/hub/zwaveDetails/json']
    }

    // ---- hub_get_radio_details nodeId row cut and cursor paging ----

    // A Z-Wave node row and its zwDevices entry, shaped like the keys the hub's Z-Wave page reads.
    private static Map zwNode(int n) {
        [nodeId: n, nodeIdHex: String.format('%02X', n), deviceId: 100 + n, deviceName: "Z-Wave device ${n}".toString(), deviceType: 'Generic Z-Wave Switch',
         status: 'OK', nodeState: 'Done', securityScheme: 'S2 Authenticated', interviewComplete: true, interviewStage: 'Complete',
         manufacturer: '0x0063', productType: '0x4952', productId: '0x3038', firmwareVersion: '5.54', listening: true, frequentListening: false,
         route: "01 -> ${n}".toString(), neighbors: (1..8).collect { it }, statistics: [msgCount: 1234, msgDelayed: 3, rtt: 25, rssi: -62, per: 0, lastSeen: '2026-12-27T10:00:00Z']]
    }
    private static String zwDetails(int count) {
        JsonOutput.toJson([enabled: true, zwaveJS: false, supportsRadioReboot: false, nodes: (1..count).collect { zwNode(it) },
                           zwDevices: (1..count).collectEntries { [(it.toString()): [id: 100 + it, name: "Z-Wave device ${it}".toString(), label: "Room ${it} light".toString(), type: 'Generic Z-Wave Switch', roomName: 'Room']] }])
    }

    def "hub_get_radio_details nodeId returns only that node's row and zwDevices entry"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> zwDetails(40) }
        hubGet.register('/hub/zwave2/getNodeState') { p -> 'Done' }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', nodeId: '7'])

        then:
        r.zwaveData.nodes*.nodeId == [7]
        r.zwaveData.zwDevices.keySet() == ['7'] as Set
        r.nodeState == 'Done'
        !r.containsKey('nextCursor')
    }

    def "hub_get_radio_details nodeId not on the node list keeps no rows and says so"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> zwDetails(3) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', nodeId: '9'])

        then:
        r.nodeError == 'Z-Wave node 9 is not on this hub: zwaveData.nodes does not list it.'
        r.zwaveData.nodes == []
        r.zwaveData.zwDevices == [:]
    }

    def "hub_get_radio_details cursor pages the Z-Wave nodes 25 at a time"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> zwDetails(40) }

        when:
        def first = script.toolGetRadioDetails([radio: 'zwave', cursor: ''])
        def second = script.toolGetRadioDetails([radio: 'zwave', cursor: first.nextCursor])

        then:
        first.zwaveData.nodes*.nodeId == (1..25).toList()
        first.zwaveData.zwDevices.size() == 25
        first.pageTotals == [zwaveNodes: 40]
        first.nextCursor == '25'
        second.zwaveData.nodes*.nodeId == (26..40).toList()
        second.zwaveData.zwDevices.keySet() == (26..40).collect { it.toString() } as Set
        !second.containsKey('nextCursor')
    }

    def "hub_get_radio_details cursor with radio omitted pages both lists with one offset"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> zwDetails(30) }
        hubGet.register('/hub/zigbeeDetails/json') { p -> JsonOutput.toJson([enabled: true, channel: 20, devices: (1..50).collect { [id: it, name: "ZB ${it}".toString()] }]) }

        when:
        def first = script.toolGetRadioDetails([cursor: '25'])

        then:
        first.zwave.zwaveData.nodes*.nodeId == (26..30).toList()
        first.zigbee.zigbeeData.devices*.id == (26..50).toList()
        first.pageTotals == [zwaveNodes: 30, zigbeeDevices: 50]
        !first.containsKey('nextCursor')
    }

    @spock.lang.Unroll
    def "hub_get_radio_details refuses #label before any hub call"() {
        when:
        script.toolGetRadioDetails(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith(msg)
        hubGet.calls.isEmpty()

        where:
        label                 | args                                    | msg
        'cursor with nodeId'  | [radio: 'zwave', nodeId: '5', cursor: ''] | "cursor does not go with nodeId"
        'cursor on matter'    | [radio: 'matter', cursor: '']           | 'cursor pages the Z-Wave node list and the Zigbee device list'
        'cursor on thread'    | [radio: 'thread', cursor: '']           | 'cursor pages the Z-Wave node list and the Zigbee device list'
        'a word cursor'       | [radio: 'zwave', cursor: 'next']        | 'cursor must be the opaque string'
        'a negative cursor'   | [radio: 'zwave', cursor: '-5']          | 'cursor -5 is out of range'
    }

    def "hub_get_radio_details refuses a cursor past the end"() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { p -> zwDetails(10) }

        when:
        script.toolGetRadioDetails([radio: 'zwave', cursor: '50'])

        then:
        thrown(IllegalArgumentException)
    }

    def "dispatch: hub_get_radio_details refuses includeDevices as an unknown argument"() {
        given:
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_read_diagnostics', [tool: 'hub_get_radio_details', args: [radio: 'zigbee', includeDevices: true]])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('includeDevices')
        hubGet.calls.isEmpty()
    }

    // Prints the envelope sizes a client receives for a 40-node hub, the way the response guard counts them.
    def "measure: hub_get_radio_details envelope sizes for 40 Z-Wave nodes"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> zwDetails(40) }
        hubGet.register('/hub/zwave2/getNodeState') { p -> 'Done' }
        Closure size = { Map a ->
            mcpDriver.callTool('hub_get_radio_details', a)
            (mcpDriver.lastRenderArgs.data as String).getBytes('UTF-8').length
        }

        when:
        int full = size([radio: 'zwave'])
        int node = size([radio: 'zwave', nodeId: '7'])
        int page1 = size([radio: 'zwave', cursor: ''])
        int page2 = size([radio: 'zwave', cursor: '25'])
        println "RADIO_SIZES full=${full} nodeId=${node} page1=${page1} page2=${page2}"

        then:
        node < full / 10
        page1 < full
        page2 < page1
    }
}

