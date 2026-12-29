package server

import groovy.json.JsonOutput
import support.ToolSpecBase

/**
 * Spec for toolListHpmPackages and toolGetHpmDrift.
 * Gateway: hub_read_apps_code -> hub_list_hpm_packages (drift folds in via includeDrift=true,
 * which attaches the toolGetHpmDrift result under a `drift` key on the list response).
 *
 * HPM stores its tracked packages in state.manifests. The /installedapp/statusJson
 * endpoint returns this as appState[].value, a JSON object keyed by manifest URL.
 * Any other shape is refused.
 *
 * Both tools share private helpers (_hpmDiscoverAppId, _hpmAssertAppIsHpm,
 * _hpmFetchManifests) tested indirectly through the public tool methods.
 */
class ToolHpmReadonlySpec extends ToolSpecBase {

    // -------------------------------------------------------------------------
    // Fixture builders
    // -------------------------------------------------------------------------

    /**
     * Minimal appsList response with HPM as a user app.
     * Discovery matches on data.type == "Hubitat Package Manager" in the apps[] tree.
     * userAppTypes[] does NOT carry a namespace field on real hubs -- the fixture
     * reflects real hub data shape (id + name only, no namespace).
     * The app-type-catalog id (101) differs from the installed-instance id (hpmAppId)
     * to ensure the implementation returns the instance id, not the type-catalog id.
     */
    private static String makeAppsListWithHpm(String hpmAppId = "37") {
        JsonOutput.toJson([
            systemAppTypes: [],
            userAppTypes  : [
                [id: "101", name: "Hubitat Package Manager"]
            ],
            apps: [
                [
                    data    : [id: hpmAppId, name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true, disabled: false, hidden: false, appTypeId: "101"],
                    children: []
                ]
            ]
        ])
    }

    /**
     * Minimal appsList response confirming a given id is HPM, with no other user apps.
     * Used by explicit-hpmAppId tests that only need the type-assertion to pass
     * and do not require userAppTypes[] entries for orphan-detection.
     */
    private static String makeAppsListWithHpmOnly(String hpmAppId = "37") {
        JsonOutput.toJson([
            systemAppTypes: [],
            userAppTypes  : [],
            apps: [
                [
                    data    : [id: hpmAppId, name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true, disabled: false, hidden: false],
                    children: []
                ]
            ]
        ])
    }

    /**
     * /hub2/userAppTypes response: flat JSON array of code definitions.
     * Each entry has at minimum an id field. This is the Apps Code registry
     * (what hub_list_apps with scope:"types" uses), not the installed-instances
     * tree in appsList (hub_list_apps with scope:"instances").
     * Child-app templates appear here even with zero running instances.
     */
    private static String makeUserAppTypes(List<String> ids = []) {
        JsonOutput.toJson(ids.collect { id -> [id: id, name: "App ${id}", namespace: "test"] })
    }

    /**
     * /hub2/userDeviceTypes response: flat JSON array of driver code definitions.
     * Despite the name, this is the Drivers Code registry (parallel role to /hub2/userAppTypes
     * for apps). Used by HPM drift for orphan-driver detection.
     */
    private static String makeUserDriverTypes(List<String> ids = []) {
        JsonOutput.toJson(ids.collect { id -> [id: id, name: "Driver ${id}", namespace: "test"] })
    }

    /** appsList with no HPM entry. */
    private static String makeAppsListNoHpm() {
        JsonOutput.toJson([
            systemAppTypes: [],
            userAppTypes  : [[id: "200", name: "Some Other App"]],
            apps: [
                [
                    data    : [id: "50", name: "Some Other App", type: "Other", user: true, disabled: false, hidden: false, appTypeId: "200"],
                    children: []
                ]
            ]
        ])
    }

    /**
     * Build a statusJson response where appState[].value is a Map (already-parsed shape).
     * This matches the live-hub shape: the hub sends value as a nested JSON
     * object, so entry.value arrives as a Map, not a String.
     * Use this fixture for happy-path tests.
     */
    private static String makeHpmStatusJson(String hpmAppId, Map manifests) {
        // value is the Map directly -- JsonOutput will serialize it as a nested JSON object,
        // and the outer JsonSlurper will parse it back to a Map, matching real hub behavior.
        JsonOutput.toJson([
            id      : hpmAppId as Integer,
            appState: [
                [name: "manifests", value: manifests]
            ],
            appSettings: []
        ])
    }

    /** statusJson whose appState[].value is a JSON-encoded String: not HPM's shape, refused. */
    private static String makeHpmStatusJsonStringValue(String hpmAppId, Map manifests) {
        def manifestsJson = JsonOutput.toJson(manifests)
        JsonOutput.toJson([
            id      : hpmAppId as Integer,
            appState: [
                [name: "manifests", value: manifestsJson]
            ],
            appSettings: []
        ])
    }

    /** statusJson with no manifests entry (HPM installed but no packages tracked). */
    private static String makeHpmStatusJsonEmpty(String hpmAppId) {
        JsonOutput.toJson([
            id      : hpmAppId as Integer,
            appState: [],
            appSettings: []
        ])
    }

    /** One fully-populated package with one app, one driver, one file. */
    private static Map onePackageManifests() {
        [
            "https://raw.githubusercontent.com/foo/bar/main/packageManifest.json": [
                packageName: "BOND Home Integration",
                version    : "1.1.2",
                beta       : false,
                author     : "Dominick Meglio",
                apps: [
                    [id: "bf7c20fb-0001-0001-0001-aabbccddeeff", name: "BOND Home App", namespace: "mavrrick", location: "https://raw.githubusercontent.com/foo/bar/main/bondApp.groovy", required: true, version: null, heID: "142"]
                ],
                drivers: [
                    [id: "163f6821-0001-0001-0001-aabbccddeeff", name: "BOND Fan", namespace: "mavrrick", location: "https://raw.githubusercontent.com/foo/bar/main/bondDriver.groovy", required: true, version: "1.0.3", heID: "89"]
                ],
                bundles: [
                    [id: "9a1b2c3d-0001-0001-0001-aabbccddeeff", name: "BOND Library", namespace: "mavrrick", location: "https://raw.githubusercontent.com/foo/bar/main/bondLib.zip", required: true]
                ],
                files: [
                    [id: "3f7ffb28-0001-0001-0001-aabbccddeeff", name: "bond.js"]
                ]
            ]
        ]
    }

    // -------------------------------------------------------------------------
    // hub_list_hpm_packages: Read master gate
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages throws when Read master is disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool("hub_list_hpm_packages", [:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    // -------------------------------------------------------------------------
    // hub_list_hpm_packages: explicit hpmAppId validation
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages throws when hpmAppId is non-numeric"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolListHpmPackages([hpmAppId: "not-a-number"])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("hpmAppId must be numeric")
    }

    def "hub_list_hpm_packages throws when explicit hpmAppId exists but belongs to a different app type"() {
        given:
        settingsMap.enableRead = true
        // App 999 exists but is type "Simple Automation Rules", not HPM
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "999", name: "Simple Automations", type: "Simple Automation Rules", user: true], children: []]
                ]
            ])
        }

        when:
        script.toolListHpmPackages([hpmAppId: "999"])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("999")
        // Must name the actual type so the caller knows what they hit
        ex.message.contains("actual type: Simple Automation Rules")
    }

    def "hub_list_hpm_packages throws when explicit hpmAppId does not exist in installed apps"() {
        given:
        settingsMap.enableRead = true
        // Installed apps list has no entry with id "998"
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }

        when:
        script.toolListHpmPackages([hpmAppId: "998"])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("998")
        ex.message.contains("not found in installed apps -- verify the ID or omit hpmAppId to use auto-discovery")
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages returns success:false, not a bad-argument error, when the installed-app list #what (hpmAppId #hpmAppId)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList', reply)

        when:
        def result = script.toolListHpmPackagesWithDrift([hpmAppId: hpmAppId, includeDrift: true])

        then:
        result.success == false
        result.error.contains(text)
        result.note.contains('Retry')
        !result.containsKey('packages')
        !result.containsKey('drift')

        where:
        what           | hpmAppId | reply                                                     | text
        'cannot be read' | null   | { p -> throw new RuntimeException('connection refused') } | 'connection refused'
        'is empty'       | '37'   | { p -> '' }                                               | 'Empty response from /hub2/appsList'
        'is not JSON'    | null   | { p -> '<html>' }                                         | 'Failed to parse /hub2/appsList'
    }

    // -------------------------------------------------------------------------
    // hub_list_hpm_packages: auto-discovery
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages auto-discovers hpmAppId when not supplied"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpm("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }

        when:
        def result = script.toolListHpmPackages([:])

        then:
        result.success == true
        result.hpmAppId == "37"
    }

    /**
     * Regression: discovery must return the installed-instance id from apps[].data.id ("37"),
     * NOT the app-type-catalog id from userAppTypes[].id ("101"). Both are present in the
     * fixture. Matching via userAppTypes[] would return "101" or fail
     * (real userAppTypes[] has no namespace field).
     */
    def "hub_list_hpm_packages discovery returns installed-instance id, not app-type-catalog id"() {
        given:
        settingsMap.enableRead = true
        // Fixture: type-catalog id = "101", installed-instance id = "37"
        hubGet.register('/hub2/appsList') { makeAppsListWithHpm("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }

        when:
        def result = script.toolListHpmPackages([:])

        then: 'returns the installed-instance id (37), not the type-catalog id (101)'
        result.success == true
        result.hpmAppId == "37"
        result.hpmAppId != "101"
    }

    def "hub_list_hpm_packages throws when HPM is not installed"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListNoHpm() }

        when:
        script.toolListHpmPackages([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("Hubitat Package Manager does not appear to be installed")
    }

    // -------------------------------------------------------------------------
    // hub_list_hpm_packages: golden path with explicit hpmAppId
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages golden path: returns single package with apps, drivers, and files"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then: 'top-level success and count'
        result.success == true
        result.hpmAppId == "37"
        result.count == 1
        result.packages.size() == 1

        and: 'package-level fields'
        def pkg = result.packages[0]
        pkg.packageName == "BOND Home Integration"
        pkg.version == "1.1.2"
        pkg.beta == false
        pkg.author == "Dominick Meglio"
        pkg.manifestUrl == "https://raw.githubusercontent.com/foo/bar/main/packageManifest.json"

        and: 'app component'
        pkg.apps.size() == 1
        pkg.apps[0].name == "BOND Home App"
        pkg.apps[0].heID == "142"
        pkg.apps[0].required == true
        pkg.apps[0].version == null

        and: 'driver component with per-component version'
        pkg.drivers.size() == 1
        pkg.drivers[0].name == "BOND Fan"
        pkg.drivers[0].heID == "89"
        pkg.drivers[0].version == "1.0.3"

        and: 'bundle component as HPM recorded it (no version given, so none)'
        pkg.bundles == [[id: "9a1b2c3d-0001-0001-0001-aabbccddeeff", name: "BOND Library",
                         location: "https://raw.githubusercontent.com/foo/bar/main/bondLib.zip", required: true]]

        and: 'file component (no heID field)'
        pkg.files.size() == 1
        pkg.files[0].name == "bond.js"
        !pkg.files[0].containsKey('heID')

        and: 'only the keys a caller acts on: no source location or namespace on apps and drivers'
        pkg.apps[0].keySet() == ['id', 'name', 'required', 'version', 'heID'] as Set
        !pkg.drivers[0].containsKey('location')
    }

    def "hub_list_hpm_packages passes HPM's own values through unchanged"() {
        given:
        settingsMap.enableRead = true
        def manifests = ["https://example.com/m.json": [packageName: "P", version: "1", beta: true, author: "A",
            apps: [[id: "a", name: "App", required: false, heID: 142]],
            drivers: [[id: "d", name: "Drv", required: true, heID: null]]]]
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }

        when:
        def pkg = script.toolListHpmPackages([hpmAppId: "37"]).packages[0]

        then:
        pkg.apps[0].heID == 142                // HPM's number, not coerced to a string
        pkg.drivers[0].heID == null
        pkg.beta == true
        pkg.bundles == []
        pkg.files == []
    }

    def "hub_list_hpm_packages reads a malformed record or component as HPM stored it, with a warning"() {
        given:
        settingsMap.enableRead = true
        def warns = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null ->
            if (level == 'warn') warns << message
        }
        def manifests = ["https://example.com/bad.json": "not a record",
                         "https://example.com/m.json": [packageName: "P", apps: ["junk"], drivers: [id: "d"]]]
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == true
        result.packages[0].packageName == null
        result.packages[1].apps == ["junk"]
        result.packages[1].drivers == []
        warns.any { it.contains('https://example.com/bad.json') && it.contains('not an object') }
        warns.any { it.contains("non-object component in 'P'") }
        warns.any { it.contains("component list in 'P' is not a list") }
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages refuses a non-boolean includeDrift (#bad) before any hub call"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolListHpmPackagesWithDrift([includeDrift: bad, packageFilter: 'BOND'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("includeDrift must be true or false (got '${bad}')")
        hubGet.calls.isEmpty()

        where:
        bad << ['true', 'false', 1]
    }

    def "hub_list_hpm_packages refuses packageFilter without includeDrift before any hub call"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolListHpmPackagesWithDrift(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('packageFilter needs includeDrift=true')
        hubGet.calls.isEmpty()

        where:
        args << [[hpmAppId: "37", packageFilter: "BOND"], [packageFilter: "BOND", includeDrift: false]]
    }

    def "hub_list_hpm_packages refuses a manifests value that is not an object"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJsonStringValue("37", onePackageManifests()) }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == false
        result.error.contains('expected a JSON object keyed by manifest URL, got String')
    }

    def "hub_list_hpm_packages auto-discovery takes the first HPM when the hub has more than one"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([systemAppTypes: [], userAppTypes: [], apps: [
                [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []],
                [data: [id: "99", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
            ]])
        }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJsonEmpty("37") }

        when:
        def result = script.toolListHpmPackages([:])

        then:
        result.success == true
        result.hpmAppId == "37"
    }

    def "hub_list_hpm_packages handles multiple packages and returns correct count"() {
        given:
        settingsMap.enableRead = true
        def manifests = onePackageManifests() + [
            "https://raw.githubusercontent.com/baz/qux/main/packageManifest.json": [
                packageName: "Second Package",
                version    : "2.0.0",
                beta       : true,
                author     : "Someone Else",
                apps: [], drivers: [], files: []
            ]
        ]
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == true
        result.count == 2
        result.packages.size() == 2
        result.packages.any { it.packageName == "BOND Home Integration" }
        result.packages.any { it.packageName == "Second Package" }
    }

    def "hub_list_hpm_packages handles package with no apps or drivers or files"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/empty/packageManifest.json": [
                packageName: "Empty Package",
                version    : "0.1.0",
                beta       : false,
                author     : "Test",
                apps: [], drivers: [], files: []
            ]
        ]
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == true
        result.count == 1
        def pkg = result.packages[0]
        pkg.apps == []
        pkg.drivers == []
        pkg.files == []
    }

    // -------------------------------------------------------------------------
    // hub_list_hpm_packages: no packages tracked (empty appState)
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages returns count=0 when no manifests entry in appState"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJsonEmpty("37") }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == true
        result.count == 0
        result.packages == []
    }

    // -------------------------------------------------------------------------
    // hub_list_hpm_packages: error paths
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages returns success=false when statusJson body is empty"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { '' }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == false
        result.error != null
        result.error.contains("Empty response from /installedapp/statusJson")
        result.hpmAppId == "37"
        result.note.contains('open Hubitat Package Manager in the hub UI')
    }

    def "hub_list_hpm_packages returns success=false with type disclosure when statusJson outer parse yields non-Map"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        // Return a JSON array -- parseText succeeds but outer is a List, not a Map
        hubGet.register('/installedapp/statusJson/37') { '[{"x":1}]' }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == false
        result.error != null
        result.error.contains("Unexpected HPM statusJson shape")
        result.error.contains("got List")
    }

    def "hub_list_hpm_packages represents null heID as null (not string 'null')"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Optional Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [[id: "uuid-2", name: "Optional App", namespace: "ns", location: "loc", required: false, version: null, heID: null]],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }

        when:
        def result = script.toolListHpmPackages([hpmAppId: "37"])

        then:
        result.success == true
        result.packages[0].apps[0].heID == null
    }

    def "a component HPM gave no heID reports heID null"() {
        given:
        settingsMap.enableRead = true
        def manifests = ["https://example.com/p.json": [
            packageName: "Pkg", version: "1.0.0",
            apps: [[id: "a", name: "Never selected", required: false]],
            drivers: [[id: "d", name: "Never selected", required: false]],
            bundles: [[id: "b", name: "Bundle", version: "2.1"]], files: [[id: "f", name: "x.css"]]]]
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }

        when:
        def pkg = script.toolListHpmPackages([hpmAppId: "37"]).packages[0]

        then:
        pkg.apps == [[id: "a", name: "Never selected", required: false, heID: null]]
        pkg.drivers == [[id: "d", name: "Never selected", required: false, heID: null]]
        pkg.bundles == [[id: "b", name: "Bundle", version: "2.1"]]
        pkg.files == [[id: "f", name: "x.css"]]
    }

    // -------------------------------------------------------------------------
    // HPM drift: Read master gate
    // -------------------------------------------------------------------------

    def "HPM drift throws when Read master is disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool("hub_list_hpm_packages", [includeDrift: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    def "HPM drift throws when hpmAppId is non-numeric"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolGetHpmDrift([hpmAppId: "not-a-number"])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("hpmAppId must be numeric")
    }

    def "HPM drift throws when explicit hpmAppId does not exist in installed apps"() {
        given:
        settingsMap.enableRead = true
        // Installed apps list has no entry with id "998"
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }

        when:
        script.toolGetHpmDrift([hpmAppId: "998"])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("998")
        ex.message.contains("not found in installed apps -- verify the ID or omit hpmAppId to use auto-discovery")
    }

    def "HPM drift throws when explicit hpmAppId belongs to a different app type"() {
        given:
        settingsMap.enableRead = true
        // App 999 exists but is type "Simple Automation Rules", not HPM
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "999", name: "Simple Automations", type: "Simple Automation Rules", user: true], children: []]
                ]
            ])
        }

        when:
        script.toolGetHpmDrift([hpmAppId: "999"])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("999")
        // Must name the actual type so the caller knows what they hit
        ex.message.contains("actual type: Simple Automation Rules")
    }

    // -------------------------------------------------------------------------
    // HPM drift: HPM not installed
    // -------------------------------------------------------------------------

    def "HPM drift throws when HPM is not installed (auto-discovery fails)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListNoHpm() }

        when:
        script.toolGetHpmDrift([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("Hubitat Package Manager does not appear to be installed")
    }

    // -------------------------------------------------------------------------
    // HPM drift: no drift (clean state)
    // -------------------------------------------------------------------------

    def "HPM drift happy path: no drift when all required components have heID and all heIDs present in Apps Code"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        // apps[] includes HPM so the explicit-id assert (_hpmAssertAppIsHpm) passes.
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // /hub2/userAppTypes (Apps Code registry): heID 142 is present -- no orphan-app signal.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        // /hub2/userDeviceTypes (Drivers Code registry): heID 89 is present -- no orphan-driver signal.
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == true
        result.packagesChecked == 1
        result.packagesWithDrift == 0
        result.totalDriftSignals == 0
        result.packages == []
    }

    def "HPM drift surfaces missing-required signal when required app has null heID"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Incomplete Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [
                    [id: "app-uuid-1", name: "Required App", namespace: "ns", location: "loc", required: true, version: null, heID: null],
                    [id: "app-uuid-2", name: "Optional App never selected", namespace: "ns", location: "loc", required: false, version: null]
                ],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps          : [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // All heIDs are null so orphan check never fires; empty registries are fine.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == true
        result.packagesWithDrift == 1
        result.totalDriftSignals == 1
        result.packages.size() == 1
        def entry = result.packages[0]
        entry.packageName == "Incomplete Pkg"
        entry.version == "1.0.0"
        entry.signals.size() == 1
        def sig = entry.signals[0]
        sig.type == "missing-required"
        sig.componentType == "app"
        sig.componentName == "Required App"
        sig.componentId == "app-uuid-1"
        sig.note.contains("Required but HPM has no hub code id")

        and: 'signals[] field-shape convention: missing-required entries omit heID (null by definition)'
        !sig.containsKey('heID')

    }

    def "HPM drift surfaces orphan-app signal when heID not in Apps Code registry"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Orphaned Pkg",
                version    : "2.0.0",
                beta       : false,
                author     : "Tester",
                apps: [
                    [id: "app-uuid-orphan", name: "Orphan App", namespace: "ns", location: "loc", required: true, version: null, heID: "999"]
                ],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        // apps[] includes HPM so the explicit-id assert passes.
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // Apps Code registry has a different app (100) but NOT 999 -- orphan-app signal fires.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["100"]) }
        // Drivers Code registry -- no driver heIDs in this package so orphan-driver is irrelevant.
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == true
        result.totalDriftSignals == 1
        def sig = result.packages[0].signals[0]
        sig.type == "orphan-app"
        sig.heID == "999"
        sig.componentName == "Orphan App"
        sig.note.contains("no longer in Apps Code")
        result.packages[0].version == "2.0.0"
    }

    // -------------------------------------------------------------------------
    // HPM drift: both signals on same package
    // -------------------------------------------------------------------------

    def "HPM drift surfaces both missing-required and orphan-app signals on same package"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Mixed Signals",
                version    : "3.0.0",
                beta       : false,
                author     : "Tester",
                apps: [
                    [id: "app-req-null", name: "Missing Required", namespace: "ns", location: "loc", required: true, version: null, heID: null],
                    [id: "app-orphan", name: "Orphan App", namespace: "ns", location: "loc", required: false, version: null, heID: "888"]
                ],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        // apps[] includes HPM so the explicit-id assert passes.
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // Apps Code registry has a different code def (999) but NOT 888 -- orphan-app signal fires.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["999"]) }
        // No drivers in this package -- Drivers Code registry is irrelevant.
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == true
        result.totalDriftSignals == 2
        result.packages.size() == 1
        result.packages[0].version == "3.0.0"
        def signals = result.packages[0].signals
        signals.any { it.type == "missing-required" }
        signals.any { it.type == "orphan-app" }
    }

    // -------------------------------------------------------------------------
    // HPM drift: packageFilter
    // -------------------------------------------------------------------------

    def "HPM drift with packageFilter narrows to matching packages only"() {
        given:
        settingsMap.enableRead = true
        def manifests = onePackageManifests() + [
            "https://example.com/other/packageManifest.json": [
                packageName: "Totally Different",
                version    : "1.0.0",
                beta       : false,
                author     : "Other",
                apps: [[id: "uuid-x", name: "Other App", namespace: "ns", location: "loc", required: true, version: null, heID: null]],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // heID 142 (BOND app) and 89 (BOND driver) are in the registries -- no orphan signals.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37", packageFilter: "BOND"])

        then:
        result.success == true
        // Only the BOND package matches the filter
        result.packagesChecked == 1
        // BOND package has no drift (heIDs present in both registries)
        result.totalDriftSignals == 0
    }

    def "HPM drift with packageFilter that matches nothing returns packagesChecked=0"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps          : [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37", packageFilter: "NoSuchPackageXYZ"])

        then:
        result.success == true
        result.packagesChecked == 0
        result.packages == []
        result.totalDriftSignals == 0
        result.note.contains("No package name contains 'NoSuchPackageXYZ'")
    }

    def "HPM drift does not flag orphan-app for child-app template present in Apps Code but with no running instance"() {
        given:
        settingsMap.enableRead = true
        // Package has a child-app template component (heID 179) with no running instance.
        def manifests = [
            "https://raw.githubusercontent.com/example/main/packageManifest.json": [
                packageName: "Parent + Child App Package",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [
                    [id: "app-uuid-parent", name: "Parent App",    namespace: "ns", location: "loc", required: true, version: null, heID: "178"],
                    [id: "app-uuid-child",  name: "Child App Rule", namespace: "ns", location: "loc", required: true, version: null, heID: "179"]
                ],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        // apps[] has only HPM (37) and the parent (178) as running instances.
        // The child-app template (179) has NO entry in apps[] -- it is not a running instance.
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37",  name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: [
                        [data: [id: "178", name: "Parent App",    type: "Parent App",    user: true], children: []]
                    ]]
                ]
            ])
        }
        // Apps Code registry has BOTH the parent (178) and the child-app template (179).
        // Drift checks this registry, not installed instances.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["178", "179"]) }
        // No drivers in this package.
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then: 'no orphan-app signal for the child-app template'
        result.success == true
        result.totalDriftSignals == 0
        result.packages == []
    }

    // -------------------------------------------------------------------------
    // Auto-discovery: BFS into children[]
    // -------------------------------------------------------------------------

    def "hub_list_hpm_packages auto-discovery finds HPM nested under a parent app in the apps tree"() {
        given:
        settingsMap.enableRead = true
        // HPM (id "37") is a child of some parent app (id "10") in the instance tree.
        // Discovery must walk children[] to find it, not just the top-level apps[].
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "10", name: "Some Parent App", type: "Some Parent", user: true], children: [
                        [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                    ]]
                ]
            ])
        }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }

        when:
        def result = script.toolListHpmPackages([:])

        then: 'found HPM nested under a parent app'
        result.success == true
        result.hpmAppId == "37"
    }

    // -------------------------------------------------------------------------
    // HPM drift: packageFilter case
    // -------------------------------------------------------------------------

    def "HPM drift packageFilter ignores case and surrounding spaces"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        // " bond " (lowercase, padded) must match "BOND Home Integration" (mixed case)
        def result = script.toolGetHpmDrift([hpmAppId: "37", packageFilter: " bond "])

        then:
        result.success == true
        result.packagesChecked == 1
        result.totalDriftSignals == 0
    }

    @spock.lang.Unroll
    def "HPM drift returns success:false naming every unreadable registry (driver registry down too: #driverRegistryDown)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { throw new RuntimeException("connection refused") }
        hubGet.register('/hub2/userDeviceTypes') { driverRegistryDown ? '' : makeUserDriverTypes(["89"]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then: 'no drift is computed from half the registries'
        result.success == false
        result.error.contains('/hub2/userAppTypes')
        result.error.contains('connection refused')
        result.error.contains('/hub2/userDeviceTypes') == driverRegistryDown
        result.note.contains('Retry for the drift check')
        !result.containsKey('packages')

        where:
        driverRegistryDown << [false, true]
    }

    def "HPM drift reports orphan-app when the Apps Code registry is empty (fresh hub)"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Orphaned On Fresh Hub",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [
                    [id: "app-uuid-1", name: "Orphan App", namespace: "ns", location: "loc", required: false, version: null, heID: "777"]
                ],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // Empty Apps Code registry -- successful fetch, just no entries.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        // Empty Drivers Code registry -- no driver heIDs in this package.
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then: 'heID 777 not in empty registry -> orphan-app signal'
        result.success == true
        result.totalDriftSignals == 1
        result.packages.size() == 1
        result.packages[0].signals[0].type == "orphan-app"
        result.packages[0].signals[0].heID == "777"
    }

    // -------------------------------------------------------------------------
    // HPM drift: driver signals
    // -------------------------------------------------------------------------

    def "HPM drift surfaces orphan-driver signal when driver heID not in Drivers Code registry"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Orphan Driver Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [],
                drivers: [[id: "drv-uuid-1", name: "Orphan Driver", namespace: "ns", location: "loc", required: true, version: "1.0.0", heID: "555"]],
                files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // Apps Code registry irrelevant (no apps in this package)
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        // Drivers Code registry has a different driver (999) but NOT 555 -- orphan-driver signal fires.
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["999"]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == true
        result.totalDriftSignals == 1
        result.packages.size() == 1
        def sig = result.packages[0].signals[0]
        sig.type == "orphan-driver"
        sig.componentType == "driver"
        sig.heID == "555"
        sig.componentName == "Orphan Driver"
        sig.note.contains("no longer in Drivers Code")
        result.packages[0].version == "1.0.0"
    }

    def "HPM drift surfaces missing-required signal for required driver with null heID"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Missing Required Driver Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [],
                drivers: [[id: "drv-uuid-1", name: "Missing Driver", namespace: "ns", location: "loc", required: true, version: "1.0.0", heID: null]],
                files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == true
        result.totalDriftSignals == 1
        result.packages[0].version == "1.0.0"
        def sig = result.packages[0].signals[0]
        sig.type == "missing-required"
        sig.componentType == "driver"
        sig.componentName == "Missing Driver"

        and: 'signals[] field-shape convention: missing-required entries omit heID (null by definition)'
        !sig.containsKey('heID')
    }

    def "HPM drift with an empty Drivers Code registry fires orphan-driver signal"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Orphan Driver Fresh Hub Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [],
                drivers: [[id: "drv-uuid-1", name: "Orphan Driver", namespace: "ns", location: "loc", required: false, version: "1.0.0", heID: "888"]],
                files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        // Empty Drivers Code registry: heID 888 not in empty set -> orphan-driver
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then: 'heID 888 not in empty registry -> orphan-driver signal'
        result.success == true
        result.totalDriftSignals == 1
        result.packages[0].signals[0].type == "orphan-driver"
        result.packages[0].signals[0].heID == "888"
    }

    @spock.lang.Unroll
    def "HPM drift returns success:false when /hub2/userDeviceTypes answers #what"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // Apps Code registry succeeds with the app's heID (142) present -- no orphan-app signal
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes', reply)

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then:
        result.success == false
        result.error.contains(text)
        result.note.contains('No drift was computed')

        where:
        what            | reply                                                   | text
        'an error'      | { p -> throw new RuntimeException("connection refused") } | 'connection refused'
        'an empty body' | { p -> '' }                                             | 'expected a JSON array, got null'
        'a JSON object' | { p -> '{"a":1}' }                                      | 'expected a JSON array, got'
    }

    def "hub_list_hpm_packages with includeDrift keeps the package list when a registry read fails"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/hub2/userAppTypes') { throw new RuntimeException("boom") }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        def result = script.toolListHpmPackagesWithDrift([hpmAppId: "37", includeDrift: true])

        then:
        result.success == true
        result.packages.size() == 1
        result.drift.success == false
        result.drift.error.contains('boom')
        !result.drift.containsKey('hpmAppId')     // already on the list result
    }

    // -------------------------------------------------------------------------
    // HPM drift: Integer heID
    // -------------------------------------------------------------------------

    def "HPM drift matches an Integer app heID against the registry"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Integer HeID Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                // heID as raw Integer -- matched against the registry
                apps: [[id: "uuid-int", name: "Integer HeID App", namespace: "ns", location: "loc", required: false, version: null, heID: 142]],
                drivers: [], files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // Registry contains "142" -- Integer 142 must match via .toString() coercion
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes([]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then: 'Integer heID 142 matches registry "142" -- no orphan signal'
        result.success == true
        result.totalDriftSignals == 0
        result.packages == []
    }

    def "HPM drift matches an Integer driver heID against the registry"() {
        given:
        settingsMap.enableRead = true
        def manifests = [
            "https://example.com/packageManifest.json": [
                packageName: "Integer HeID Driver Pkg",
                version    : "1.0.0",
                beta       : false,
                author     : "Tester",
                apps: [],
                // heID as raw Integer on a driver entry -- matched against the registry
                drivers: [[id: "drv-uuid-int", name: "Integer HeID Driver", namespace: "ns", location: "loc", required: false, version: "1.0.0", heID: 55]],
                files: []
            ]
        ]
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", manifests) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes([]) }
        // Registry contains "55" -- Integer 55 must match via .toString() coercion
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["55"]) }

        when:
        def result = script.toolGetHpmDrift([hpmAppId: "37"])

        then: 'Integer driver heID 55 matches registry "55" -- no orphan signal'
        result.success == true
        result.totalDriftSignals == 0
        result.packages == []
    }

    def "gateway dispatch: hub_read_apps_code(tool='hub_list_hpm_packages') produces same shape as direct toolListHpmPackages call"() {
        given:
        settingsMap.useGateways = true  // gateway-name dispatch requires gateway mode on
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }

        when:
        def direct  = script.toolListHpmPackages([hpmAppId: "37"])
        def gateway = script.executeTool('hub_read_apps_code', [tool: 'hub_list_hpm_packages', args: [hpmAppId: "37"]])

        then: 'both paths return success=true with deep structural equality'
        direct.success == true
        gateway.success == true
        gateway == direct
    }

    def "gateway dispatch: hub_read_apps_code(tool='hub_list_hpm_packages', includeDrift=true) nests drift block matching direct toolGetHpmDrift call"() {
        given:
        settingsMap.useGateways = true  // gateway-name dispatch requires gateway mode on
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        // includeDrift=true attaches the toolGetHpmDrift result, without its `success`, under `drift`.
        def direct  = script.toolGetHpmDrift([hpmAppId: "37"])
        def gateway = script.executeTool('hub_read_apps_code', [tool: 'hub_list_hpm_packages', args: [hpmAppId: "37", includeDrift: true]])

        then: 'both paths return success=true; gateway nests the drift block under a `drift` key'
        direct.success == true
        gateway.success == true
        gateway.drift == direct.findAll { k, v -> k != 'success' }
    }

    // -------------------------------------------------------------------------
    // dispatch envelopes
    // -------------------------------------------------------------------------

    @spock.lang.Unroll
    def "hub_list_hpm_packages via dispatch maps Read disabled to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [:])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages via dispatch maps non-numeric hpmAppId to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: 'not-a-number'])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('hpmAppId must be numeric')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages via dispatch maps HPM not installed to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListNoHpm() }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [:])

        then:
        response.result?.isError == true
        response.result.content[0].text.contains('HPM not found in installed apps')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages via dispatch returns golden path package (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: '37'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.count == 1
        inner.packages[0].packageName == 'BOND Home Integration'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages via dispatch returns count=0 when manifests entry is missing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { makeAppsListWithHpmOnly("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJsonEmpty("37") }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: '37'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.count == 0

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages includeDrift via dispatch maps Read disabled to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [includeDrift: true])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages includeDrift via dispatch maps non-numeric hpmAppId to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: 'not-a-number', includeDrift: true])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('hpmAppId must be numeric')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages includeDrift via dispatch returns no-drift happy path under drift key (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: '37', includeDrift: true])

        then: 'drift fields nest under the `drift` key on the list response'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.drift.packagesChecked == 1
        inner.drift.packagesWithDrift == 0
        inner.drift.totalDriftSignals == 0

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages includeDrift via dispatch surfaces orphan-app signal under drift key (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        // heID 142 is NOT in the registry — orphan-app signal expected.
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["999"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: '37', includeDrift: true])

        then: 'orphan-app signal surfaces in the nested drift block'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.drift.totalDriftSignals >= 1
        inner.drift.packages.any { it.signals?.any { s -> s.type == 'orphan-app' } }

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages includeDrift via dispatch handles packageFilter no-match under drift key (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "37", name: "Hubitat Package Manager", type: "Hubitat Package Manager", user: true], children: []]
                ]
            ])
        }
        hubGet.register('/hub2/userAppTypes') { makeUserAppTypes(["142"]) }
        hubGet.register('/hub2/userDeviceTypes') { makeUserDriverTypes(["89"]) }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: '37', packageFilter: 'NoSuchPackage', includeDrift: true])

        then: 'packageFilter narrows the nested drift block to zero packages'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.drift.packagesChecked == 0

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_hpm_packages via dispatch maps wrong-type explicit hpmAppId to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        // App 999 exists but is not HPM
        hubGet.register('/hub2/appsList') {
            JsonOutput.toJson([
                systemAppTypes: [],
                userAppTypes  : [],
                apps: [
                    [data: [id: "999", name: "Simple Automation", type: "Simple Automation Rules", user: true], children: []]
                ]
            ])
        }

        when:
        def response = mcpDriver.callTool('hub_list_hpm_packages', [hpmAppId: '999'])

        then:
        response.result?.isError == true
        response.result.content[0].text.contains('is not Hubitat Package Manager (actual type: Simple Automation Rules)')

        where:
        useGateways << [true, false]
    }

    def "hub_list_hpm_packages pages by 25 and counts every package"() {
        given:
        settingsMap.enableRead = true
        def base = onePackageManifests().values().first()
        hubGet.register('/hub2/appsList') { makeAppsListWithHpm("37") }
        hubGet.register('/installedapp/statusJson/37') { makeHpmStatusJson("37", (1..26).collectEntries { ["https://example.com/p${it}.json".toString(), base] }) }

        when:
        def first = script.toolListHpmPackages([cursor: ""])
        def last = script.toolListHpmPackages([cursor: first.nextCursor])

        then:
        [first.count, first.total] == [25, 26]
        [last.count, last.total] == [1, 26]
        !last.containsKey('nextCursor')
    }

    def "hub_list_hpm_packages with includeDrift reads HPM's record once"() {
        given:
        settingsMap.enableRead = true
        def reads = []
        hubGet.register('/hub2/appsList') { reads << 'apps'; makeAppsListWithHpm("37") }
        hubGet.register('/installedapp/statusJson/37') { reads << 'status'; makeHpmStatusJson("37", onePackageManifests()) }
        hubGet.register('/hub2/userAppTypes') { reads << 'appTypes'; makeUserAppTypes([]) }
        hubGet.register('/hub2/userDeviceTypes') { reads << 'driverTypes'; makeUserDriverTypes([]) }

        when:
        def result = script.toolListHpmPackagesWithDrift([includeDrift: true])

        then:
        result.drift.packagesChecked == 1
        reads == ['apps', 'status', 'appTypes', 'driverTypes']
    }
}
