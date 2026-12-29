package server

import support.HubHttpException
import support.TestHub
import support.TestLocation
import support.ToolSpecBase
import spock.lang.Shared
import groovy.json.JsonSlurper

/**
 * Spec for hub_set_system_settings in libraries/mcp-system-lib.groovy (issue #259):
 *   toolSetSystemSettings -> hub_set_system_settings (hub-GLOBAL location/identity settings write)
 *
 * Wire format (verified live against a real hub):
 *   READ current state: GET /hub/details/json -> {hubName,timeZone,latitude,longitude,zipCode,
 *                       tempScale,dateFormat,timeFormat,ttsCurrent,mdnsName,...}
 *   WRITE (wholesale):  POST /location/update {name,timeZone,latitude,longitude,clock,dateFormat,
 *                       zipCode,temperatureScale,voice,mdnsName} -- read-merge: build from the current
 *                       values, override only the provided args; hubName is the `name` field.
 *   darkMode, restartBonjour, dismissAlert, network, accessLimit and uiSsl each have their own endpoint.
 *
 * The GET is stubbed via hubGet.register; the POST is captured via script.metaClass.hubInternalPostJson.
 * timeZone, network, accessLimit and uiSsl are confirm-gated (enableWrite()+lastBackupTimestamp satisfy it).
 *
 * Also covers toolSetHsm -> hub_set_hsm, the other location-backed write in the same library.
 */
class ToolSystemSettingsSpec extends ToolSpecBase {

    // The current-state JSON the hub returns from /hub/details/json (the read-merge source).
    private static final String DETAILS = '{"hubName":"CrameHub","timeZone":"US/Eastern","latitude":28.3078,' +
        '"longitude":-81.3681,"zipCode":"34744","tempScale":"F","dateFormat":"MDY","timeFormat":"12",' +
        '"ttsCurrent":"Nicole","mdnsName":"hubitat",' +
        '"timeZones":[{"id":"US/Eastern","label":"US/Eastern"},{"id":"America/Chicago","label":"America/Chicago"},{"id":"UTC","label":"UTC"}],' +
        '"ttsVoices":[{"id":"Nicole","label":"Nicole (Australian English)"},{"id":"Matthew","label":"Matthew (US English)"}],' +
        '"users":[{"email":"owner@example.com","admin":true}]}'

    // From /hub2/networkConfiguration: the DNS values a DHCP or DNS save fills in when the call leaves them out.
    private static String netConfig(boolean usingStatic, Map over = [:]) {
        groovy.json.JsonOutput.toJson([usingStaticIP: usingStatic, dhcpNameServers: ['8.8.4.4', '1.0.0.1'],
            staticNameServers: '9.9.9.9, 149.112.112.112', useDNSFallover: true, lanAutoneg: 'AUTONEG'] + over)
    }

    @Shared private TestLocation sharedLocation = new TestLocation()

    private Map posted   // captured POST: [path: ..., body: <parsed JSON map>]

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    def setup() {
        sharedLocation.hub = new TestHub()
        posted = [:]
        hubGet.register('/hub/details/json') { params -> DETAILS }
        hubGet.register('/hub2/networkConfiguration') { params -> netConfig(false) }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            posted.path = path
            posted.body = new JsonSlurper().parseText(body)
            return [success: true]
        }
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L   // matches the harness fixed now()
    }

    def "hub_set_hsm returns a non-null previousStatus when HSM has never reported"() {
        given:
        sharedLocation.hsmStatus = null

        when:
        def result = script.toolSetHsm('armHome')

        then:
        result.success == true
        result.previousStatus == 'unknown'
        result.newMode == 'armHome'
    }

    // ---------- no-args validation ----------

    def "no settable field provided throws IllegalArgumentException listing the fields"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('hubName')
        ex.message.contains('temperatureScale')
        ex.message.contains('timeZone')
        posted.isEmpty()
    }

    def "confirm-only (no settable field) still throws -- confirm is not a settable field"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    // ---------- read-merge POST /location/update ----------

    def "temperatureScale-only read-merges the FULL payload from /hub/details/json into one POST"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([temperatureScale: 'C'])

        then:
        result.success == true
        result.applied == ['temperatureScale']
        posted.path == '/location/update'
        posted.body.temperatureScale == 'C'      // changed
        // every other field preserved from the current /hub/details/json (no blanking)
        posted.body.name == 'CrameHub'
        posted.body.timeZone == 'US/Eastern'
        posted.body.latitude == 28.3078
        posted.body.longitude == -81.3681
        posted.body.zipCode == '34744'
        posted.body.clock == '12'                // timeFormat -> clock, carried through
        posted.body.dateFormat == 'MDY'
        posted.body.voice == 'Nicole'            // ttsCurrent -> voice, carried through
        posted.body.mdnsName == 'hubitat'
    }

    def "hubName maps to the payload's name field; others preserved"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft'])

        then:
        result.success == true
        result.applied == ['hubName']
        posted.body.name == 'Loft'
        posted.body.temperatureScale == 'F'   // preserved from cur.tempScale
        posted.body.timeZone == 'US/Eastern'
    }

    def "latitude/longitude override only those fields; the rest come from the current state"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([latitude: 51.5074, longitude: -0.1278])

        then:
        result.success == true
        result.applied as Set == ['latitude', 'longitude'] as Set
        posted.body.latitude == 51.5074
        posted.body.longitude == -0.1278
        posted.body.timeZone == 'US/Eastern'
        posted.body.temperatureScale == 'F'
    }

    @spock.lang.Unroll
    def "zipCode #zip overrides the payload zipCode"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([zipCode: zip])

        then:
        result.success == true
        result.applied == ['zipCode']
        posted.body.zipCode == zip

        where:
        zip << ['SW1A 1AA', 34744]
    }

    // ---------- temperatureScale validation ----------

    def "temperatureScale must be F or C (#bad rejected)"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([temperatureScale: bad])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('temperatureScale')
        posted.isEmpty()

        where:
        bad << ['f', 'c', 'Fahrenheit', 'K', '']
    }

    // ---------- lat/long range validation ----------

    def "out-of-range / non-numeric #key=#val is rejected (-> isError validation result) with no POST"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([(key): val])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(key)
        posted.isEmpty()

        where:
        key         | val
        'latitude'  | 91
        'latitude'  | -91
        'longitude' | 181
        'longitude' | -181
        'latitude'  | 'notanumber'
    }

    def "string coordinates coerce to numbers in the payload"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([latitude: '45.0', longitude: '-120.5'])

        then:
        result.success == true
        posted.body.latitude == 45.0       // coerced to a number, not the string "45.0"
        posted.body.longitude == -120.5
    }

    // ---------- confirm gate (timeZone only) ----------

    def "timeZone change WITHOUT confirm throws the destructive gate and makes no POST"() {
        given:
        settingsMap.enableWrite = true   // no backup, no confirm

        when:
        script.toolSetSystemSettings([timeZone: 'America/Chicago'])

        then:
        thrown(IllegalArgumentException)
        posted.isEmpty()
    }

    def "timeZone change WITH confirm + recent backup is allowed and says to reboot the hub"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([timeZone: 'America/Chicago', confirm: true])

        then:
        result.success == true
        result.applied == ['timeZone']
        posted.body.timeZone == 'America/Chicago'
        result.note.contains('Reboot the hub (hub_reboot) after a timeZone change')
    }

    def "confirm is NOT required for non-timeZone fields (no backup present)"() {
        given:
        settingsMap.enableWrite = true   // deliberately NO backup timestamp

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft'])

        then:
        result.success == true
        result.applied == ['hubName']
    }

    // ---------- darkMode (independent setter: GET /hub/applyDarkMode/<bool>) ----------

    def "darkMode=true fires GET /hub/applyDarkMode/true and reports it applied"() {
        given:
        enableWrite()
        hubGet.register('/hub/applyDarkMode/true') { params -> "" }   // HTTP 200 empty body

        when:
        def result = script.toolSetSystemSettings([darkMode: true])

        then:
        result.success == true
        result.applied == ['darkMode']
        hubGet.calls.any { it.path == '/hub/applyDarkMode/true' }
        // darkMode-ONLY: no location read-merge, no /location/update POST
        hubGet.calls.every { it.path != '/hub/details/json' }
        posted.isEmpty()
    }

    def "darkMode=false fires GET /hub/applyDarkMode/false"() {
        given:
        enableWrite()
        hubGet.register('/hub/applyDarkMode/false') { params -> "" }

        when:
        def result = script.toolSetSystemSettings([darkMode: false])

        then:
        result.success == true
        result.applied == ['darkMode']
        hubGet.calls.any { it.path == '/hub/applyDarkMode/false' }
        posted.isEmpty()
    }

    def "a darkMode-only call is valid and makes NO /location/update POST"() {
        given:
        enableWrite()
        hubGet.register('/hub/applyDarkMode/true') { params -> "" }

        when:
        def result = script.toolSetSystemSettings([darkMode: true])

        then:
        result.success == true
        result.applied == ['darkMode']
        posted.isEmpty()                                            // proves no POST /location/update
        hubGet.calls.every { it.path != '/hub/details/json' }       // proves no read-merge GET
    }

    def "combined hubName + darkMode applies BOTH (location POST + dark-mode setter)"() {
        given:
        enableWrite()
        hubGet.register('/hub/applyDarkMode/true') { params -> "" }

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft', darkMode: true])

        then:
        result.success == true
        result.applied as Set == ['hubName', 'darkMode'] as Set
        posted.path == '/location/update'
        posted.body.name == 'Loft'
        hubGet.calls.any { it.path == '/hub/applyDarkMode/true' }
    }

    def "darkMode-only with the STRING 'false' applies light mode (not coerced truthy)"() {
        given:
        enableWrite()
        hubGet.register('/hub/applyDarkMode/false') { params -> "" }

        when:
        // Groovy treats the String "false" as truthy; the tool coerces via equalsIgnoreCase, so the
        // wire value must be /false (a bare `args.darkMode ?` would wrongly send /true).
        def result = script.toolSetSystemSettings([darkMode: 'false'])

        then:
        result.success == true
        result.applied == ['darkMode']
        hubGet.calls.any { it.path == '/hub/applyDarkMode/false' }
    }

    def "a darkMode endpoint failure returns the structured error mentioning dark mode; prior location change is in applied"() {
        given:
        enableWrite()
        // The location leg succeeds (POST stubbed in setup), then the dark-mode endpoint throws.
        hubGet.register('/hub/applyDarkMode/true') { params -> throw new RuntimeException('404 Not Found') }

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft', darkMode: true])

        then:
        result.success == false
        result.error == 'Failed to apply dark mode: 404 Not Found'
        result.applied == ['hubName']          // the location change committed before the dark-mode leg
        result.note.contains('The change may still have landed')
        posted.path == '/location/update'      // the location leg DID run and succeed
    }

    def "a darkMode-only endpoint failure returns success=false with empty applied"() {
        given:
        enableWrite()
        hubGet.register('/hub/applyDarkMode/true') { params -> throw new RuntimeException('404 Not Found') }

        when:
        def result = script.toolSetSystemSettings([darkMode: true])

        then:
        result.success == false
        result.error.toLowerCase().contains('dark mode')
        result.applied == []
        posted.isEmpty()
    }

    // ---------- error envelopes (no false-green) ----------

    def "a failing POST returns the structured error envelope (does NOT throw)"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            throw new RuntimeException('relay down')
        }

        when:
        def result = script.toolSetSystemSettings([hubName: 'Boom', darkMode: true, uiSsl: true, confirm: true])

        then:
        result.success == false
        result.error.contains('relay down')
        result.applied == []
        result.note.contains('Not sent: darkMode, uiSsl')
        result.note.contains('may still have landed')
    }

    def "a non-success POST body surfaces success=false (no false-green)"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            [success: false, message: 'bad value']
        }

        when:
        def result = script.toolSetSystemSettings([temperatureScale: 'C', darkMode: true])

        then:
        result.success == false
        result.error.contains('bad value')
        result.applied == []
        result.note.startsWith('Not sent: darkMode. Nothing was changed.')
    }

    def "an empty /location/update reply is an unknown outcome, not 'nothing was changed'"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> null }

        when:
        def result = script.toolSetSystemSettings([temperatureScale: 'C'])

        then:
        result.success == false
        result.note.contains('may still have landed')
        !result.note.contains('Nothing was changed')
    }

    def "a non-JSON /location/update reply is an unknown outcome, not 'nothing was changed'"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [_unparseable: true, message: 'hub returned a non-JSON body'] }

        when:
        def result = script.toolSetSystemSettings([temperatureScale: 'C'])

        then:
        result.success == false
        result.error.contains('non-JSON body')
        result.note.contains('may still have landed')
        !result.note.contains('Nothing was changed')
    }

    def "an unreadable /hub/details/json surfaces a structured error and makes NO POST"() {
        given:
        enableWrite()
        hubGet.register('/hub/details/json') { params -> throw new RuntimeException('details down') }

        when:
        def result = script.toolSetSystemSettings([temperatureScale: 'C'])

        then:
        result.success == false
        result.error.contains('current hub settings')
        posted.isEmpty()
    }

    def "an empty /hub/details/json reply is refused before any leg runs, since a merge would blank the other settings"() {
        given:
        enableWrite()
        hubGet.register('/hub/details/json') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([temperatureScale: 'C', darkMode: true])

        then:
        result.success == false
        result.error.contains('cannot safely merge')
        result.applied == []
        posted.isEmpty()
        hubGet.calls*.path == ['/hub/details/json']
    }

    @spock.lang.Unroll
    def "a #leg request the hub answers with an HTTP error passes on its message, what applied and what was not sent"() {
        given: 'the location leg applies first, and uiSsl is the last leg'
        enableWrite()
        def busy = new HubHttpException(500, 'Server Error', '{"message":"Hub is busy"}')
        hubGet.register('/hub/advanced/certificateJson') { params -> '{"sslEnabled":false}' }
        hubGet.register(path) { params -> throw busy }
        script.metaClass.hubInternalPostForm = { String p, Map body, int t = 420, boolean r = false -> throw busy }
        script.metaClass.hubInternalPostJson = { String p, String body, int t = 420, boolean r = false ->
            if (p == path) throw busy
            return [success: true]
        }

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft', uiSsl: true, confirm: true] + args)

        then:
        result.success == false
        result.error.endsWith(': Hub is busy')
        result.applied == applied
        result.note.contains('Already applied: [hubName].') == !applied.isEmpty()
        result.note.contains('Not sent: uiSsl.') == (leg != 'uiSsl')

        where:
        leg              | path                                    | args                                 | applied
        'location'       | '/location/update'                      | [:]                                  | []
        'darkMode'       | '/hub/applyDarkMode/true'               | [darkMode: true]                     | ['hubName']
        'restartBonjour' | '/hub/advanced/setRestartBonjour/true'  | [restartBonjour: true]               | ['hubName']
        'dismissAlert'   | '/hub/dismissAlert'                     | [dismissAlert: [key: 'hubLowMemory']] | ['hubName']
        'network'        | '/hub/advanced/switchToDhcp'            | [network: [ipMode: 'dhcp']]          | ['hubName']
        'accessLimit'    | '/hub/advanced/limitAccessJson'         | [accessLimit: [mode: 'unrestricted']] | ['hubName']
        'uiSsl'          | '/hub/toggleUISSLEnabled'               | [:]                                  | ['hubName']
    }

    // ---------- Hub Details settings: ttsVoice, timeFormat, dateFormat, mdnsName ----------

    def "ttsVoice, timeFormat, dateFormat and mdnsName go into the same read-merged POST"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([ttsVoice: 'Matthew', timeFormat: '24', dateFormat: 'YMD', mdnsName: 'loft-hub'])

        then:
        result.success == true
        result.applied == ['ttsVoice', 'timeFormat', 'dateFormat', 'mdnsName']
        posted.body.voice == 'Matthew'
        posted.body.clock == '24'
        posted.body.dateFormat == 'YMD'
        posted.body.mdnsName == 'loft-hub'
        posted.body.name == 'CrameHub'           // the rest preserved
        posted.body.timeZone == 'US/Eastern'
    }

    def "a later leg's failure still names the mdnsName the hub stored"() {
        given:
        enableWrite()
        def reads = 0
        hubGet.register('/hub/details/json') { params -> reads++ == 0 ? DETAILS : DETAILS.replace('"mdnsName":"hubitat"', '"mdnsName":"badname"') }
        hubGet.register('/hub/applyDarkMode/true') { params -> throw new RuntimeException('timeout') }

        when:
        def result = script.toolSetSystemSettings([mdnsName: 'Bad name!', darkMode: true])

        then:
        result.success == false
        result.applied == ['mdnsName']
        result.note.contains("The hub stored mdnsName as 'badname', not 'Bad name!'.")
    }

    def "hubName and mdnsName are trimmed, and the mdnsName read-back compares the trimmed name"() {
        given:
        enableWrite()
        def reads = 0
        hubGet.register('/hub/details/json') { params -> reads++ == 0 ? DETAILS : DETAILS.replace('"mdnsName":"hubitat"', '"mdnsName":"loft-hub"') }

        when:
        def result = script.toolSetSystemSettings([hubName: '  Loft  ', mdnsName: ' loft-hub '])

        then:
        result.success == true
        posted.body.name == 'Loft'
        posted.body.mdnsName == 'loft-hub'
        result.note == 'Read back the current values with hub_get_info.'
    }

    @spock.lang.Unroll
    def "mdnsName is read back after the save: #why"() {
        given:
        enableWrite()
        def reads = 0
        hubGet.register('/hub/details/json') { params ->
            if (reads++ == 0) return DETAILS
            if (after == null) throw new RuntimeException('timeout')
            return DETAILS.replace('"mdnsName":"hubitat"', '"mdnsName":"' + after + '"')
        }

        when:
        def result = script.toolSetSystemSettings([mdnsName: sent])

        then:
        result.success == true
        result.applied == ['mdnsName']
        posted.body.mdnsName == sent
        result.note == 'Read back the current values with hub_get_info.' + extra

        where:
        why                    | sent        | after       || extra
        'stored as sent'       | 'loft-hub'  | 'loft-hub'  || ''
        'altered by the hub'   | 'Bad name!' | 'badname'   || " The hub stored mdnsName as 'badname', not 'Bad name!'."
        'could not be read'    | 'loft-hub'  | null        || ' mdnsName could not be read back; the hub may have altered it.'
    }

    @spock.lang.Unroll
    def "#field=#val is refused before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([(field): val])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(text)
        posted.isEmpty()
        hubGet.calls.isEmpty()

        where:
        field        | val     | text
        'timeFormat' | '13'    | "timeFormat must be '12' or '24'"
        'dateFormat' | 'mdy'   | "dateFormat must be 'MDY', 'DMY' or 'YMD'"
        'hubName'    | '   '   | 'hubName must be a non-empty string'
        'hubName'    | ''      | 'hubName must be a non-empty string'
        'hubName'    | null    | 'hubName must be a non-empty string'
        'mdnsName'   | ''      | 'mdnsName must be a non-empty string'
        'ttsVoice'   | 7       | 'ttsVoice must be a non-empty string'
        'timeZone'   | ' '     | 'timeZone must be a non-empty string'
        'zipCode'    | [a: 1]  | 'zipCode must be a string'
        'zipCode'    | null    | 'zipCode must be a string'
    }

    def "a ttsVoice the hub does not offer is refused with the valid ids, before any leg runs"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([ttsVoice: 'Robot', darkMode: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("ttsVoice 'Robot' is not one the hub offers")
        ex.message.contains('Valid: Nicole, Matthew')
        posted.isEmpty()
        !hubGet.calls.any { it.path.startsWith('/hub/applyDarkMode') }
    }

    @spock.lang.Unroll
    def "a timeZone or ttsVoice is not sent when the hub returns no list to check it against (#why)"() {
        given:
        enableWrite()
        hubGet.register('/hub/details/json') { params -> details }

        when:
        def result = script.toolSetSystemSettings([timeZone: 'America/Chicago', ttsVoice: 'Nicole', confirm: true])

        then:
        result.success == false
        result.error.contains('no list to check timeZone and ttsVoice against')
        result.note.contains('Nothing was changed')
        posted.isEmpty()

        where:
        why                         | details
        'no lists'                  | '{"hubName":"x","timeZone":"UTC"}'
        'entries without an id'     | '{"hubName":"x","timeZone":"UTC","timeZones":[{"label":"UTC"}],"ttsVoices":["Nicole"]}'
    }

    def "a timeZone the hub does not offer is refused with examples, before the dark mode, alert and network legs"() {
        given:
        enableWrite()
        def many = (1..12).collect { [id: "Zone/${it}".toString(), label: "Zone ${it}".toString()] }
        hubGet.register('/hub/details/json') { params -> groovy.json.JsonOutput.toJson([hubName: 'x', timeZone: 'Zone/1', timeZones: many]) }

        when:
        script.toolSetSystemSettings([timeZone: 'Mars/Olympus', darkMode: true, dismissAlert: [key: 'k'], network: [ipMode: 'dhcp'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("timeZone 'Mars/Olympus' is not one the hub offers")
        ex.message.contains('The hub offers 12, e.g. Zone/1, Zone/2')
        ex.message.contains('Settings > Hub Details')
        posted.isEmpty()
        hubGet.calls*.path == ['/hub/details/json']
    }

    def "a valid timeZone passes the hub-list check"() {
        given:
        enableWrite()

        when:
        def result = script.toolSetSystemSettings([timeZone: 'UTC', confirm: true])

        then:
        result.success == true
        posted.body.timeZone == 'UTC'
    }

    @spock.lang.Unroll
    def "dismissAlert #why is refused before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([dismissAlert: da])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(text)
        hubGet.calls.isEmpty()

        where:
        why                              | da                                   | text
        'with an unknown key'            | [key: 'k', versoin: '1']             | 'dismissAlert has unknown key(s) versoin'
        'with an unknown key and no key' | [kye: 'k']                           | 'dismissAlert has unknown key(s) kye'
        'that is not an object'          | 'k'                                  | 'dismissAlert must be {key'
        'with a number key'              | [key: 7]                             | 'dismissAlert must be {key'
        'with a blank key'               | [key: '  ']                          | 'dismissAlert must be {key'
        'with a list version'            | [key: 'k', version: ['1']]           | 'dismissAlert must be {key'
        'with an object version'         | [key: 'k', version: [v: 1]]          | 'dismissAlert must be {key'
    }

    @spock.lang.Unroll
    def "hub_set_system_settings via dispatch refuses a bad ttsVoice as an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [ttsVoice: 'Robot'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("ttsVoice 'Robot' is not one the hub offers")
        posted.isEmpty()

        where:
        useGateways << [true, false]
    }

    // ---------- dispatch envelope ----------

    def "hub_set_system_settings via dispatch returns the success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [hubName: 'Dispatch'])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.applied == ['hubName']

        where:
        useGateways << [true, false]
    }

    def "hub_set_system_settings darkMode via dispatch returns the success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/hub/applyDarkMode/true') { params -> "" }

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [darkMode: true])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.applied == ['darkMode']
        hubGet.calls.any { it.path == '/hub/applyDarkMode/true' }

        where:
        useGateways << [true, false]
    }

    // ---------- network config (independent confirm-gated legs; param names RE'd from vue-hub2-network-settings.min.js) ----------

    def "network DHCP fires GET /hub/advanced/switchToDhcp with nameserver+useDNSFallover and no /location/update POST"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.8.8&useDNSFallover=true') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp', nameserver: '8.8.8.8', useDNSFallover: true], confirm: true])

        then:
        result.success == true
        result.applied == ['network.dhcp']
        hubGet.calls.any { it.key == '/hub/advanced/switchToDhcp?nameserver=8.8.8.8&useDNSFallover=true' }
        posted.isEmpty()   // network is its own leg, never /location/update
    }

    def "network static IP fires GET /hub/advanced/switchToStaticIp with address+netmask+gateway+nameserver"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToStaticIp?address=192.168.1.50&netmask=255.255.255.0&gateway=192.168.1.1&nameserver=1.1.1.1') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'static', address: '192.168.1.50',
            netmask: '255.255.255.0', gateway: '192.168.1.1', nameserver: '1.1.1.1'], confirm: true])

        then:
        result.success == true
        result.applied == ['network.staticIp']
        hubGet.calls.any { it.key == '/hub/advanced/switchToStaticIp?address=192.168.1.50&netmask=255.255.255.0&gateway=192.168.1.1&nameserver=1.1.1.1' }
    }

    def "network ethernetAutoneg sends the hub's own mode name"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/network/ethernetMode/FIXED_100') { params -> 'done' }

        when:
        def result = script.toolSetSystemSettings([network: [ethernetAutoneg: ' FIXED_100 '], confirm: true])

        then:
        result.success == true
        result.applied == ['network.ethernetAutoneg']
        !result.note.contains('reboot')
    }

    def "an Ethernet mode the hub does not know fails with the hub's list, sent as one path segment"() {
        given: 'the hub answers a bad mode with 200 and this text (live)'
        enableWrite()
        hubGet.register('/hub/advanced/network/ethernetMode/..%2Freboot') { params -> 'invalid mode, valid modes are: [AUTONEG, FIXED_100, FIXED_10]' }

        when:
        def result = script.toolSetSystemSettings([network: [ethernetAutoneg: '../reboot'], confirm: true])

        then:
        result.success == false
        result.error == 'Failed to set the Ethernet mode: invalid mode, valid modes are: [AUTONEG, FIXED_100, FIXED_10]'
        result.applied == []
        result.note.startsWith('Not applied: network.ethernetAutoneg; the hub refused the change.')
        !result.note.contains('may still have landed')
        !result.containsKey('refused')
    }

    @spock.lang.Unroll
    def "network DHCP keeps the DNS values the call leaves out: #net"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp'] + net, confirm: true])

        then:
        result.success == true
        hubGet.calls.find { it.path == '/hub/advanced/switchToDhcp' }.params == sent
        hubGet.calls.any { it.path == '/hub2/networkConfiguration' } == read

        where:
        net                                         | read  | sent
        [:]                                         | true  | [nameserver: '8.8.4.4, 1.0.0.1', useDNSFallover: true]
        [nameserver: '1.1.1.1']                     | true  | [nameserver: '1.1.1.1', useDNSFallover: true]
        [nameserver: '']                            | true  | [nameserver: '', useDNSFallover: true]
        [useDNSFallover: false]                     | true  | [nameserver: '8.8.4.4, 1.0.0.1', useDNSFallover: false]
        [nameserver: '1.1.1.1', useDNSFallover: true] | false | [nameserver: '1.1.1.1', useDNSFallover: true]
    }

    @spock.lang.Unroll
    def "DNS alone is saved without touching the IP mode (static IP #usingStatic, #net)"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { params -> netConfig(usingStatic) }
        stubAccessForm { body -> [status: 200, data: '{"success":true}'] }

        when:
        def result = script.toolSetSystemSettings([network: net, confirm: true])

        then:
        result.success == true
        result.applied == ['network.dns']
        forms == [[path: '/hub/advanced/dnsSettings', body: sent]]
        !result.note.contains('reboot')
        !hubGet.calls.any { it.path.startsWith('/hub/advanced/') }

        where:
        usingStatic | net                       | sent
        false       | [nameserver: '1.1.1.1']   | [dhcpNameservers: '1.1.1.1', staticNameservers: '9.9.9.9, 149.112.112.112', useDNSFallover: true]
        true        | [nameserver: '1.1.1.1']   | [dhcpNameservers: '8.8.4.4, 1.0.0.1', staticNameservers: '1.1.1.1', useDNSFallover: true]
        false       | [useDNSFallover: 'false'] | [dhcpNameservers: '8.8.4.4, 1.0.0.1', staticNameservers: '9.9.9.9, 149.112.112.112', useDNSFallover: false]
        false       | [nameserver: '']          | [dhcpNameservers: '', staticNameservers: '9.9.9.9, 149.112.112.112', useDNSFallover: true]
    }

    @spock.lang.Unroll
    def "a DNS save fails with the hub's message, or as unknown when there was none: #reply"() {
        given:
        enableWrite()
        stubAccessForm { body -> if (reply == null) throw new RuntimeException('Read timed out'); [status: 200, data: reply] }

        when:
        def result = script.toolSetSystemSettings([network: [nameserver: 'banana', useDNSFallover: true, wifiSsid: 'x'], confirm: true])

        then:
        result.success == false
        result.error == "Failed to save the DNS settings: ${text}"
        result.applied == []
        result.note.contains('Not applied: network.nameserver, network.useDNSFallover, network.wifiSsid')
        result.note.contains('may still have landed') == !refused
        result.note.contains('the hub refused the change') == refused

        where:
        reply                                                | text                            | refused
        '{"success":false,"message":"Invalid DNS: banana"}'  | 'Invalid DNS: banana'           | true
        '{"success":false}'                                  | "no success in the hub's reply" | true
        '<html>login</html>'                                 | "no success in the hub's reply" | false
        null                                                 | 'Read timed out'                | false
    }

    @spock.lang.Unroll
    def "a network change that would overwrite unread DNS settings is refused before anything is sent: #net, #why"() {
        given:
        enableWrite()
        hubGet.register('/hub2/networkConfiguration') { params -> if (config == null) throw new RuntimeException('busy'); config }
        stubAccessForm { body -> [status: 200, data: '{"success":true}'] }

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft', network: net, confirm: true])

        then:
        result.success == false
        result.error.contains("Could not read the hub's current DNS settings")
        result.error.contains(text)
        result.applied == []
        result.note == 'Nothing was changed. Retry' + (net.ipMode ? ', or name both network.nameserver and network.useDNSFallover.' : ' in a minute, or change DNS in the hub UI (Settings > Network).')
        posted.isEmpty()
        forms.isEmpty()
        !hubGet.calls.any { it.path.startsWith('/hub/advanced/') }

        where:
        net                     | why              | config                               | text
        [ipMode: 'dhcp']        | 'read fails'     | null                                 | 'busy'
        [nameserver: '1.1.1.1'] | 'read fails'     | null                                 | 'busy'
        [ipMode: 'dhcp']        | 'no fallback'    | netConfig(false, [useDNSFallover: null]) | 'left out its IP mode or DNS fallback'
        [nameserver: '1.1.1.1'] | 'no IP mode'     | netConfig(false, [usingStaticIP: null])  | 'left out its IP mode or DNS fallback'
    }

    @spock.lang.Unroll
    def "an IP-mode change says it needs a reboot, on a later leg's failure too: #net"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp') { params -> '' }
        hubGet.register('/hub/advanced/switchToStaticIp') { params -> '' }
        hubGet.register('/hub/advanced/setWiFiNetworkInfo') { params -> 'no such network' }

        when:
        def result = script.toolSetSystemSettings([network: net, confirm: true])

        then:
        result.success == !net.wifiSsid
        result.note.contains('takes effect at the next reboot (hub_reboot); until then the hub answers on its current address')

        where:
        net << [[ipMode: 'dhcp'], [ipMode: 'dhcp', wifiSsid: 'x'],
                [ipMode: 'static', address: '192.168.1.50', netmask: '255.255.255.0', gateway: '192.168.1.1', nameserver: '1.1.1.1']]
    }

    @spock.lang.Unroll
    def "a network change over the cloud (#cloud) warns that undoing it may take LAN access"() {
        given:
        enableWrite()
        script.metaClass._isCloudRequest = { -> cloud }
        String answer = 'done'
        hubGet.register('/hub/advanced/network/ethernetMode/AUTONEG') { params -> answer }
        hubGet.register('/hub/applyDarkMode/true') { params -> '' }
        String warning = 'undoing it then takes LAN access'

        when: 'the refusal without confirm'
        script.toolSetSystemSettings([network: [ethernetAutoneg: 'AUTONEG']])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        ex.message.contains(warning) == cloud

        when:
        def done = script.toolSetSystemSettings([network: [ethernetAutoneg: 'AUTONEG'], confirm: true])
        def other = script.toolSetSystemSettings([darkMode: true])
        answer = 'invalid mode'
        def refused = script.toolSetSystemSettings([network: [ethernetAutoneg: 'AUTONEG'], confirm: true])

        then:
        done.note.contains(warning) == cloud
        done.note.contains('can briefly disconnect the hub') == !cloud
        !other.note.contains(warning)
        !refused.note.contains(warning)      // nothing about the network changed

        where:
        cloud << [true, false]
    }

    @spock.lang.Unroll
    def "the cloud warning stays when part of the network change landed or may have landed: #why"() {
        given:
        enableWrite()
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/hub/advanced/switchToDhcp') { params -> if (why == 'no answer') throw new RuntimeException('Read timed out'); '' }
        hubGet.register('/hub/advanced/setWiFiNetworkInfo') { params -> 'no such network' }
        stubAccessForm { body -> [status: 200, data: '{"success":false,"message":"Choose an access mode."}'] }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp', nameserver: '', useDNSFallover: true]] + more + [confirm: true])

        then:
        result.success == false
        result.applied == applied
        result.note.contains('undoing it then takes LAN access')
        result.note.contains('at the next reboot')

        where:
        why                      | more                                                                                           | applied
        'a later leg refused'    | [network: [ipMode: 'dhcp', nameserver: '', useDNSFallover: true, wifiSsid: 'x']]                | ['network.dhcp']
        'no answer'              | [:]                                                                                            | []
        'the access limit fails' | [accessLimit: [mode: 'all']]                                                                   | ['network.dhcp']
    }

    def "a Wi-Fi password in the hub's refusal is masked before the text is cut"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/setWiFiNetworkInfo') { params -> 'x' * 195 + 'secret123' }

        when:
        def result = script.toolSetSystemSettings([network: [wifiSsid: 'MyNet', wifiPassword: 'secret123'], confirm: true])

        then:
        result.success == false
        result.error.endsWith('x***')
    }

    def "network WiFi fires GET /hub/advanced/setWiFiNetworkInfo with ssid+psk (psk = wifiPassword)"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/setWiFiNetworkInfo?ssid=MyNet&psk=secret123') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [wifiSsid: 'MyNet', wifiPassword: 'secret123'], confirm: true])

        then:
        result.success == true
        result.applied == ['network.wifi']
        hubGet.calls.any { it.key == '/hub/advanced/setWiFiNetworkInfo?ssid=MyNet&psk=secret123' }
    }

    def "a network-only call makes NO /location/update POST"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp'], confirm: true])

        then:
        result.success == true
        result.applied == ['network.dhcp']
        posted.isEmpty()
        hubGet.calls.every { it.path != '/hub/details/json' }   // no location read-merge
    }

    def "network requires confirm (can disconnect the hub) and makes no hub call without it"() {
        given:
        settingsMap.enableWrite = true   // Write master on, but no backup/confirm

        when:
        script.toolSetSystemSettings([network: [ipMode: 'dhcp']])

        then:
        thrown(IllegalArgumentException)
        posted.isEmpty()
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }
    }

    def "network static IP missing #missing is rejected (-> isError validation result) before any hub call"() {
        given:
        enableWrite()
        def net = [ipMode: 'static', address: '192.168.1.50', netmask: '255.255.255.0', gateway: '192.168.1.1', nameserver: '1.1.1.1']
        net.remove(missing)

        when:
        script.toolSetSystemSettings([network: net, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(missing)
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }

        where:
        missing << ['address', 'netmask', 'gateway', 'nameserver']
    }

    def "network with an invalid ipMode is rejected (-> isError validation result)"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([network: [ipMode: 'bogus'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('ipMode')
    }

    def "network with an unknown sub-field is rejected (-> isError validation result)"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([network: [bogusKey: 'x'], confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    def "a network is not an object is rejected (-> isError validation result)"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([network: 'not-a-map', confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    def "a network sub-op failure returns success=false with applied listing what succeeded (partial apply)"() {
        given:
        enableWrite()
        // DHCP leg succeeds; the ethernet leg then throws -> partial apply.
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true') { params -> '' }
        hubGet.register('/hub/advanced/network/ethernetMode/AUTONEG') { params -> throw new RuntimeException('link down') }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp', ethernetAutoneg: 'AUTONEG'], confirm: true])

        then:
        result.success == false
        result.error == 'Failed to set the Ethernet mode: link down'
        result.applied == ['network.dhcp']   // the DHCP leg committed before the ethernet leg failed
        result.note.contains('Already applied: [network.dhcp]. Not applied: network.ethernetAutoneg (')
    }

    def "combined location + network applies BOTH (one /location/update POST + the network leg)"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([hubName: 'Loft', network: [ipMode: 'dhcp'], confirm: true])

        then:
        result.success == true
        result.applied as Set == ['hubName', 'network.dhcp'] as Set
        posted.path == '/location/update'
        posted.body.name == 'Loft'
        hubGet.calls.any { it.key == '/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true' }
    }

    def "network via dispatch returns the success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true') { params -> '' }

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [network: [ipMode: 'dhcp'], confirm: true])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.applied == ['network.dhcp']

        where:
        useGateways << [true, false]
    }

    // ---------- WiFi values with characters that need encoding ----------

    def "WiFi ssid+psk reach the query map RAW -- the encoding is HTTPBuilder's job, not ours"() {
        // These values are exactly the ones that used to be hand-encoded (space, @, &, =).
        // They now ride the query map untouched: HTTPBuilder URL-encodes query values itself,
        // so pre-encoding would DOUBLE-encode ('My Net' -> 'My+Net' -> 'My%2BNet') and the hub
        // would store the literal '+'. The mock recomposes path?k=v from the map without
        // encoding, which is why the expected key below carries the raw characters -- including
        // a '&' and '=' inside the psk value, harmless here because registration and lookup
        // compose the key identically.
        given:
        enableWrite()
        hubGet.register('/hub/advanced/setWiFiNetworkInfo?ssid=My Net&psk=p@ss&w=rd') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [wifiSsid: 'My Net', wifiPassword: 'p@ss&w=rd'], confirm: true])

        then:
        result.success == true
        result.applied == ['network.wifi']

        and: 'the values are verbatim in the query map -- no %40/%26/%3D and no + for the space'
        def call = hubGet.calls.find { it.path == '/hub/advanced/setWiFiNetworkInfo' }
        call != null
        call.params.ssid == 'My Net'
        call.params.psk == 'p@ss&w=rd'
    }

    // ---------- the hub answers a refused IP-mode or Wi-Fi change with 200 and the error text ----------

    @spock.lang.Unroll
    def "a #leg change the hub refuses in its reply text fails, masks the password and stops the later legs"() {
        given:
        enableWrite()
        hubGet.register(path) { params -> 'Cannot join with hunter2-pass' }

        when:
        def result = script.toolSetSystemSettings([network: net + [wifiPassword: 'hunter2-pass'], uiSsl: true, confirm: true])

        then:
        result.success == false
        result.error.contains('Cannot join with ***')
        !result.toString().contains('hunter2-pass')
        result.applied == []
        result.note.contains("Not applied: network.${first}")
        !result.note.contains('may still have landed')
        result.note.contains('Not sent: uiSsl')

        where:
        leg      | path                                | first      | net
        'static' | '/hub/advanced/switchToStaticIp'    | 'ipMode'   | [ipMode: 'static', address: '192.168.1.50', netmask: '255.255.255.0', gateway: '192.168.1.1', nameserver: '1.1.1.1', wifiSsid: 'x']
        'DHCP'   | '/hub/advanced/switchToDhcp'        | 'ipMode'   | [ipMode: 'dhcp', wifiSsid: 'x']
        'Wi-Fi'  | '/hub/advanced/setWiFiNetworkInfo'  | 'wifiSsid' | [wifiSsid: 'x']
    }

    @spock.lang.Unroll
    def "network fields the change would not use are refused before any hub call: #net"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([network: net, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(named)
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }

        where:
        net                                                                                                                | named
        [ipMode: 'dhcp', address: '192.168.1.50']                                                                          | 'network.address'
        [ethernetAutoneg: 'AUTONEG', netmask: '255.255.255.0', gateway: '192.168.1.1']                                          | 'network.netmask, network.gateway'
        [wifiSsid: 'x', address: '192.168.1.50']                                                                           | 'network.address'
        [ipMode: 'static', address: '192.168.1.50', netmask: '255.255.255.0', gateway: '192.168.1.1', nameserver: '1.1.1.1', useDNSFallover: true] | 'network.useDNSFallover'
        [ethernetAutoneg: 'AUTONEG', wifiSsid: '']                                                                              | 'network.wifiSsid must be a non-empty string'
        [ipMode: 'dhcp', wifiSsid: ' ']                                                                                    | 'network.wifiSsid must be a non-empty string'
        [wifiSsid: [a: 1]]                                                                                                 | 'network.wifiSsid must be a non-empty string'
        [ethernetAutoneg: true]                                                                                            | 'network.ethernetAutoneg must be a non-empty string'
        [ethernetAutoneg: ' ']                                                                                             | 'network.ethernetAutoneg must be a non-empty string'
        [nameserver: ['1.1.1.1']]                                                                                          | 'network.nameserver must be a string'
        [nameserver: '1.1.1.1', wifiPassword: 'x']                                                                         | 'network.wifiPassword requires network.wifiSsid'
        [nameserver: '1.1.1.1', address: '192.168.1.50']                                                                   | 'network.address can only be set with'
        [:]                                                                                                                | 'network is empty'
    }

    // ---------- ordered multi-leg apply ----------

    def "an ordered multi-leg network apply records the legs in apply order"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true') { params -> '' }
        hubGet.register('/hub/advanced/network/ethernetMode/AUTONEG') { params -> 'done' }
        hubGet.register('/hub/advanced/setWiFiNetworkInfo?ssid=x&psk=') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp', ethernetAutoneg: 'AUTONEG', wifiSsid: 'x'], confirm: true])

        then:
        result.success == true
        // exact order: IP mode -> Ethernet autoneg -> WiFi
        result.applied == ['network.dhcp', 'network.ethernetAutoneg', 'network.wifi']
    }

    // ---------- truthy-string trap (mirrors the darkMode string test) ----------

    def "useDNSFallover as the STRING 'false' wires useDNSFallover=false (not coerced truthy)"() {
        given:
        enableWrite()
        // Groovy treats the String "false" as truthy; the tool coerces via equalsIgnoreCase, so the
        // query must end useDNSFallover=false (a bare `network.useDNSFallover ?` would send true).
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=false') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp', useDNSFallover: 'false'], confirm: true])

        then:
        result.success == true
        result.applied == ['network.dhcp']
        hubGet.calls.any { it.key.endsWith('useDNSFallover=false') }
    }

    // ---------- network-only first-leg failure ----------

    def "a network-only first-leg failure returns success=false with applied == []"() {
        given:
        enableWrite()
        // The very first leg (IP mode) throws -> nothing committed.
        hubGet.register('/hub/advanced/switchToDhcp?nameserver=8.8.4.4, 1.0.0.1&useDNSFallover=true') { params -> throw new RuntimeException('link down') }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp'], confirm: true])

        then:
        result.success == false
        result.applied == []
        result.error.toLowerCase().contains('dhcp')
    }

    // ---------- FIX 2: reject network shapes that apply zero legs ----------

    def "network with wifiPassword but no wifiSsid is rejected (-> isError validation result) before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings([network: [wifiPassword: 'secret'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('wifiSsid')
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }
    }

    def "network with only static fields (no ipMode) forms no leg and is rejected (-> isError validation result)"() {
        given:
        enableWrite()

        when:
        // address/netmask/gateway are consumed ONLY by ipMode='static'; without ipMode this no-ops.
        script.toolSetSystemSettings([network: [address: '192.168.1.50', netmask: '255.255.255.0', gateway: '192.168.1.1'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('ipMode')
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }
    }

    // ---------- P1: WiFi PSK is redacted from the hub debug log ----------

    def "the debug-log path redaction masks the WiFi psk value (no plaintext password in logs)"() {
        expect:
        // _redactSecretsInPath is the single seam every internal-HTTP log line passes the path through.
        script._redactSecretsInPath('/hub/advanced/setWiFiNetworkInfo?ssid=My+Net&psk=secret123') ==
            '/hub/advanced/setWiFiNetworkInfo?ssid=My+Net&psk=***'
        // ssid (not secret) is preserved; the psk value is gone.
        !script._redactSecretsInPath('/hub/advanced/setWiFiNetworkInfo?ssid=My+Net&psk=secret123').contains('secret123')
        // also masks password=/psw= variants, leaves non-secret query values intact, null-safe.
        script._redactSecretsInPath('/x?password=hunter2&keep=1') == '/x?password=***&keep=1'
        script._redactSecretsInPath('/x?a=1&b=2') == '/x?a=1&b=2'
        script._redactSecretsInPath(null) == null
    }

    // ---------- restartBonjour, accessLimit, uiSsl ----------
    // From the hub's Settings > Network and Hub Certificate pages (vue-hub2-network-settings,
    // vue-hub2-hub-certificate, fw 2.5.3.149): limitAccessJson takes a form body mode + newline-joined
    // entries and answers {success, message, code}; toggleUISSLEnabled takes {"toggleSSLEnableFlag":bool}
    // and answers {status:"success"}; certificateJson carries sslEnabled beside the certificate and key.

    private List forms

    private void stubAccessForm(Closure reply) {
        forms = []
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean r = false ->
            forms << [path: path, body: body]
            reply(body)
        }
    }

    private List stubSsl(boolean current, Map toggleReply = [status: 'success']) {
        def toggles = []
        hubGet.register('/hub/advanced/certificateJson') { params ->
            '{"sslEnabled":' + current + ',"certificate":"CERTDATA","privateKey":"KEYDATA"}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            toggles << [path: path, body: new JsonSlurper().parseText(body)]
            return toggleReply
        }
        return toggles
    }

    def "restartBonjour uses the network page's own setter and needs no confirm"() {
        given:
        settingsMap.enableWrite = true
        hubGet.register('/hub/advanced/setRestartBonjour/true') { params -> '' }

        when:
        def result = script.toolSetSystemSettings([restartBonjour: true])

        then:
        result.success == true
        result.applied == ['restartBonjour']
        posted.isEmpty()
    }

    def "accessLimit posts the form the network page sends and reports it applied"() {
        given:
        enableWrite()
        stubAccessForm { body -> [status: 200, data: '{"success":true,"message":"Saved"}'] }

        when:
        def result = script.toolSetSystemSettings([accessLimit: [mode: 'addresses', entries: [' 192.168.1.20 ', '192.168.1.21']], confirm: true])

        then:
        result.success == true
        result.applied == ['accessLimit']
        forms == [[path: '/hub/advanced/limitAccessJson', body: [mode: 'addresses', entries: '192.168.1.20\n192.168.1.21']]]
        result.note.contains('access list')
    }

    @spock.lang.Unroll
    def "accessLimit unrestricted sends empty entries, and the hub's JSON reply is read #form"() {
        given:
        enableWrite()
        stubAccessForm { body -> [status: 200, data: reply] }

        when:
        def result = script.toolSetSystemSettings([accessLimit: [mode: 'unrestricted'], confirm: true])

        then:
        result.success == true
        forms[0].body == [mode: 'unrestricted', entries: '']
        !result.note.contains('access list')

        where:
        form                               | reply
        'as text'                          | '{"success":true}'
        'already parsed by the HTTP layer' | [success: true]
    }

    def "accessLimit passes on the hub's own refusal of a malformed entry"() {
        given:
        enableWrite()
        stubAccessForm { body -> [status: 200, data: '{"success":false,"message":"Invalid IPv4 address: banana"}'] }

        when:
        def result = script.toolSetSystemSettings([accessLimit: [mode: 'addresses', entries: ['banana']], confirm: true])

        then:
        result.success == false
        result.error == 'The hub did not save the access limit: Invalid IPv4 address: banana'
        result.applied == []
        result.note.contains('The access limit is unchanged')
    }

    @spock.lang.Unroll
    def "accessLimit #why is refused before any hub call"() {
        given:
        enableWrite()
        stubAccessForm { body -> [status: 200, data: '{"success":true}'] }

        when:
        script.toolSetSystemSettings([accessLimit: value, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(text)
        forms.isEmpty()

        where:
        why                          | value                                     | text
        'not an object'              | 'subnets'                                 | 'accessLimit must be {mode, entries}'
        'with an unknown key'        | [mode: 'subnets', entris: ['10.0.0.0/8']] | 'unknown key(s) entris'
        'unknown key before missing' | [entris: ['10.0.0.0/8']]                  | 'unknown key(s) entris'
        'entries with unrestricted'  | [mode: 'unrestricted', entries: ['10.0.0.1']] | "entries cannot be used with mode 'unrestricted'"
    }

    @spock.lang.Unroll
    def "accessLimit #value goes to the hub as sent, and the hub's refusal is passed on"() {
        given: "the hub's own refusals of a missing mode and a missing list (live)"
        enableWrite()
        stubAccessForm { body -> [status: 200, data: groovy.json.JsonOutput.toJson([success: false, message: message])] }

        when:
        def result = script.toolSetSystemSettings([accessLimit: value, confirm: true])

        then:
        forms*.body == [sent]
        result.success == false
        result.error == "The hub did not save the access limit: ${message}"

        where:
        value                                          | message                                   | sent
        [entries: ['10.0.0.1']]                        | 'Choose an access mode.'                  | [mode: '', entries: '10.0.0.1']
        [mode: 'all']                                  | 'Choose an access mode.'                  | [mode: 'all', entries: '']
        [mode: 'addresses']                            | 'Enter between 1 and 256 allowed entries.' | [mode: 'addresses', entries: '']
        [mode: 'addresses', entries: 'banana']         | 'Invalid IPv4 address: banana'            | [mode: 'addresses', entries: 'banana']
        [mode: 'addresses', entries: ['banana', 7]]    | 'Invalid IPv4 address: banana'            | [mode: 'addresses', entries: 'banana\n7']
    }

    @spock.lang.Unroll
    def "#field without confirm is refused by the destructive gate before any hub call"() {
        given:
        enableWrite()
        stubAccessForm { body -> [status: 200, data: '{"success":true}'] }
        def toggles = stubSsl(false)

        when:
        script.toolSetSystemSettings([(field): value])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        forms.isEmpty()
        toggles.isEmpty()
        hubGet.calls.isEmpty()

        where:
        field         | value
        'accessLimit' | [mode: 'unrestricted']
        'uiSsl'       | true
    }

    @spock.lang.Unroll
    def "#args.keySet() with a value that is neither true nor false is refused, never sent as false"() {
        given:
        enableWrite()

        when:
        script.toolSetSystemSettings(args + [confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "${label} must be true or false, got: ${shown}"
        hubGet.calls.isEmpty()
        posted.isEmpty()

        where:
        args                                              | label                     | shown
        [darkMode: 'on']                                  | 'darkMode'                | 'on'
        [darkMode: null]                                  | 'darkMode'                | 'null'
        [restartBonjour: 1]                               | 'restartBonjour'          | '1'
        [uiSsl: 'yes']                                    | 'uiSsl'                   | 'yes'
        [network: [ipMode: 'dhcp', useDNSFallover: 1]]    | 'network.useDNSFallover'  | '1'
    }

    def "restartBonjour and uiSsl take the strings 'true' and 'false' as booleans, like darkMode"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/setRestartBonjour/false') { params -> '' }
        def toggles = stubSsl(false)

        when:
        def result = script.toolSetSystemSettings([restartBonjour: 'false', uiSsl: 'TRUE', confirm: true])

        then:
        result.success == true
        result.applied == ['restartBonjour', 'uiSsl']
        hubGet.calls.any { it.path == '/hub/advanced/setRestartBonjour/false' }
        toggles*.body == [[toggleSSLEnableFlag: true]]
        result.note.contains('must now use https')
    }

    @spock.lang.Unroll
    def "accessLimit never claims it is unchanged when the hub gave no answer (#why)"() {
        given:
        enableWrite()
        stubAccessForm { body -> if (why == 'timeout') throw new RuntimeException('Read timed out'); [status: 200, data: ''] }

        when:
        def result = script.toolSetSystemSettings([accessLimit: [mode: 'addresses', entries: ['192.168.1.20']], confirm: true])

        then:
        result.success == false
        result.note.contains('Check it with hub_get_info(includeNetwork=true)')
        !result.note.contains('unchanged')

        where:
        why << ['timeout', 'empty reply']
    }

    def "a failed restartBonjour or uiSsl request says what to check before retrying"() {
        given:
        enableWrite()
        stubSsl(false)
        hubGet.register('/hub/advanced/setRestartBonjour/true') { params -> throw new RuntimeException('link down') }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> throw new RuntimeException('closed') }

        when:
        def bonjour = script.toolSetSystemSettings([restartBonjour: true])
        def ssl = script.toolSetSystemSettings([uiSsl: true, confirm: true])

        then:
        [bonjour.success, ssl.success] == [false, false]
        bonjour.error == 'Failed to set restartBonjour: link down'
        bonjour.note.contains('The change may still have landed')
        bonjour.note.contains('network.restartBonjourOnSchedule')
        ssl.error.contains('Failed to set uiSsl: closed')
        ssl.note.contains('uiSslEnabled before retrying')
    }

    def "a failed first network leg names every network change not applied"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/switchToDhcp') { params -> throw new RuntimeException('refused') }

        when:
        def result = script.toolSetSystemSettings([network: [ipMode: 'dhcp', wifiSsid: 'guest'], confirm: true])

        then:
        result.applied == []
        result.note.contains('Not applied: network.ipMode, network.wifiSsid')
        !result.note.contains('Already applied')
    }

    def "uiSsl toggles HTTPS when it differs, and never returns the certificate or key"() {
        given:
        enableWrite()
        def toggles = stubSsl(false)

        when:
        def result = script.toolSetSystemSettings([uiSsl: true, confirm: true])

        then:
        result.success == true
        result.applied == ['uiSsl']
        toggles == [[path: '/hub/toggleUISSLEnabled', body: [toggleSSLEnableFlag: true]]]
        result.note.contains('https')
        !result.toString().contains('CERTDATA')
        !result.toString().contains('KEYDATA')
    }

    def "uiSsl already in the requested state sends nothing and says so"() {
        given:
        enableWrite()
        def toggles = stubSsl(true)

        when:
        def result = script.toolSetSystemSettings([uiSsl: true, confirm: true])

        then:
        result.success == true
        result.applied == []
        result.alreadySet == ['uiSsl']
        !result.note.contains('https')
        toggles.isEmpty()
    }

    def "uiSsl false turns HTTPS off and says the hub UI is back on http"() {
        given:
        enableWrite()
        def toggles = stubSsl(true)

        when:
        def result = script.toolSetSystemSettings([uiSsl: false, confirm: true])

        then:
        result.applied == ['uiSsl']
        toggles*.body == [[toggleSSLEnableFlag: false]]
        result.note.contains('must now use http for the hub UI')
    }

    def "uiSsl reports a toggle the hub did not confirm, and an unreadable current state"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/setRestartBonjour/true') { params -> '' }
        def toggles = stubSsl(false, [status: 'error'])

        when:
        def refused = script.toolSetSystemSettings([restartBonjour: true, uiSsl: true, confirm: true])
        stubSsl(false, [status: 'error', message: 'keystore is locked'])
        def explained = script.toolSetSystemSettings([uiSsl: true, confirm: true])
        hubGet.register('/hub/advanced/certificateJson') { params -> '<html>login</html>' }
        def unreadable = script.toolSetSystemSettings([restartBonjour: true, uiSsl: true, confirm: true])

        then:
        refused.success == false
        refused.error.contains('did not confirm the HTTPS change (status error)')
        explained.error.contains('keystore is locked')
        unreadable.success == false
        unreadable.error.contains('Could not read the hub\'s HTTPS setting')
        unreadable.note == 'Already applied: [restartBonjour]. HTTPS was not changed.'
        refused.note == 'Already applied: [restartBonjour]. Check hub_get_info(includeNetwork=true) uiSslEnabled.'
        [refused.applied, unreadable.applied] == [['restartBonjour']] * 2
        toggles.size() == 1
    }

    def "legs run location, darkMode, restartBonjour, dismissAlert, network, accessLimit, uiSsl"() {
        given:
        enableWrite()
        def order = []
        hubGet.register('/hub/applyDarkMode/true') { params -> order << 'darkMode'; '' }
        hubGet.register('/hub/advanced/setRestartBonjour/false') { params -> order << 'restartBonjour'; '' }
        hubGet.register('/hub/dismissAlert') { params -> order << 'dismissAlert'; '' }
        hubGet.register('/hub/advanced/network/ethernetMode/AUTONEG') { params -> order << 'network'; 'done' }
        hubGet.register('/hub/advanced/certificateJson') { params -> '{"sslEnabled":false}' }
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean r = false ->
            order << 'accessLimit'; [status: 200, data: '{"success":true}'] }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            order << (path == '/location/update' ? 'location' : 'uiSsl')
            path == '/location/update' ? [success: true] : [status: 'success']
        }

        when:
        def result = script.toolSetSystemSettings([uiSsl: true, accessLimit: [mode: 'unrestricted'], network: [ethernetAutoneg: 'AUTONEG'],
            dismissAlert: [key: 'hubLowMemory'], restartBonjour: false, darkMode: true, hubName: 'Loft', confirm: true])

        then:
        result.success == true
        order == ['location', 'darkMode', 'restartBonjour', 'dismissAlert', 'network', 'accessLimit', 'uiSsl']
        result.applied == ['hubName', 'darkMode', 'restartBonjour', 'dismissAlert', 'network.ethernetAutoneg', 'accessLimit', 'uiSsl']
    }

    def "a failed leg keeps what applied and names the later legs it did not send"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/setRestartBonjour/true') { params -> '' }
        hubGet.register('/hub/advanced/network/ethernetMode/FIXED_10') { params -> throw new RuntimeException('link down') }
        def toggles = stubSsl(false)
        stubAccessForm { body -> [status: 200, data: '{"success":true}'] }

        when:
        def result = script.toolSetSystemSettings([restartBonjour: true, network: [ethernetAutoneg: 'FIXED_10'],
            accessLimit: [mode: 'unrestricted'], uiSsl: true, confirm: true])

        then:
        result.success == false
        result.applied == ['restartBonjour']
        result.note.contains('Not applied: network.ethernetAutoneg (')
        result.note.contains('Not sent: accessLimit, uiSsl')
        forms.isEmpty()
        toggles.isEmpty()
    }

    def "a refused access limit stops before uiSsl"() {
        given:
        enableWrite()
        def toggles = stubSsl(false)
        stubAccessForm { body -> [status: 200, data: '{"success":false,"message":"Invalid subnet: 10.0.0.0/33"}'] }

        when:
        def result = script.toolSetSystemSettings([accessLimit: [mode: 'subnets', entries: ['10.0.0.0/33']], uiSsl: true, confirm: true])

        then:
        result.success == false
        result.error.contains('Invalid subnet: 10.0.0.0/33')
        !result.containsKey('code')
        result.note.contains('Not sent: uiSsl')
        toggles.isEmpty()
    }

    def "accessLimit via dispatch: a refusal is an isError result with the hub's message (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        stubAccessForm { body -> [status: 200, data: '{"success":false,"message":"Invalid IPv4 address: 10.0.0.x"}'] }

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [accessLimit: [mode: 'addresses', entries: ['10.0.0.x']], confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Invalid IPv4 address: 10.0.0.x')

        where:
        useGateways << [true, false]
    }

    def "accessLimit via dispatch: an unknown key is an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [accessLimit: [mode: 'subnets', subnet: '10.0.0.0/8'], confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('unknown key(s) subnet')

        where:
        useGateways << [true, false]
    }
}
