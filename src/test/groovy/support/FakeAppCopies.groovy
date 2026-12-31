package support

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/**
 * The hub's own export and import of an app, as live calls answer them. Both are methods of an installed child app,
 * answer null from a disabled one, and take any app's id. {@code apps} is the hub's installed-app tree:
 * id -> [name, type, parentId, disabled, user, settings, state]. A setting is its value, or a Map of its type and value.
 */
class FakeAppCopies {
    static final int COPY = 4250
    /** The child app a create call adds. */
    static final int HELPER = 900
    static final String PAUSED = " <span class='text-hubitat-danger'>(Paused)</span>"

    final Map<Integer, Map> apps = [
        21 : [name: 'Rule Machine', type: 'Rule Machine', parentId: null],
        100: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]
    ]
    /** The app ids of each export call, and the parsed JSON of each import call. */
    final List<List> exports = []
    final List<Map> imports = []
    /** The child app each call was made on. */
    final List<Integer> handles = []
    final List<Integer> disabled = []
    final List<Integer> deleted = []
    int treeReads = 0

    /** The hub leaves the app of a force delete in place. */
    boolean keepsHelper
    /** What the export call answers; null builds it from {@code apps}. */
    Closure export
    /** The export's deviceReplacements. */
    Map devices = [:]
    /** What the import creates: id -> app row. Null means the app of the file beside the source. */
    Map<Integer, Map> creates
    /** The top-level app the hub adds on request: its id and name. */
    Map adds
    /** Runs before the copy is created; a throw here means it never was. */
    Closure onImport = {}
    /** Runs after the copy exists; a throw here is an answer the hub lost. */
    Closure afterImport = {}
    Closure tree = { treeJson() }

    FakeAppCopies(Object script, HubInternalGetMock hubGet) {
        hubGet.register('/hub2/appsList') { treeReads++; tree.call() }
        script.metaClass.getChildAppsByParentId = { Object parent -> apps.findAll { it.value.parentId == (parent as Integer) }.keySet().collect { new Handle(it) } }
        script.metaClass.getAppByAppId = { id -> apps[id as Integer] ? [id: id, label: apps[id as Integer].name] : null }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            if (path.startsWith('/installedapp/forcedelete/')) {
                Integer gone = path.split('/')[3] as Integer
                deleted << gone
                if (!keepsHelper) apps.remove(gone)
            } else if (path.startsWith('/installedapp/createchild/')) {
                List parts = path.split('/') as List
                apps[HELPER] = [name: parts[4], type: java.net.URLDecoder.decode(parts[4], 'UTF-8'), parentId: parts[6] as Integer]
                return [status: 302, location: "/installedapp/configure/${HELPER}".toString()]
            } else if (path.startsWith('/installedapp/create/') && adds) {
                apps[adds.id] = [name: adds.name, type: adds.name, parentId: null]
                return [status: 302, location: "/installedapp/configure/${adds.id}".toString()]
            }
            [status: 302, location: '/installedapp/list']
        }
        script.metaClass.toolSetAppDisabled = { Map args -> disabled << (args.appId as Integer); [success: true] }
    }

    class Handle {
        final int id

        Handle(int id) { this.id = id }

        String exportAppData(List ids) {
            handles << id
            exports << ids
            if (apps[id].disabled) return null
            export != null ? export.call() : ids.every { apps[it as Integer] } ? exportJson(ids) : null
        }

        String importAppData(String json) {
            handles << id
            if (apps[id].disabled) return null
            Map data = new JsonSlurper().parseText(json) as Map
            imports << data
            onImport.call()
            Map row = data.appReplacements.values().find { !data.appReplacements.containsKey(it.parentAppInstalledAppId?.toString()) } as Map
            Map<Integer, Map> added = creates != null ? creates : [(COPY): [name: row.appLabel, type: row.appTypeName, parentId: 21]]
            apps.putAll(added)
            afterImport.call()
            Integer copy = added.find { id, app -> app.type == row.appTypeName && added[app.parentId]?.type != row.appTypeName }?.key
            copy == null ? null : answerFor(copy)
        }

        /** The live answer: the copy under its parent in newAppMap, or by itself, and in newAppList both and every app below. */
        private String answerFor(Integer copy) {
            Closure children = { Integer id -> apps.findAll { it.value.parentId == id }.keySet().toList() }
            Integer parent = apps[copy].parentId
            List below = children(copy), family = [copy] + below + below.collectMany { children(it) }
            JsonOutput.toJson([newDeviceList: [], newAppList: family + (parent == null ? [] : [parent]), newAppMap: parent == null ?
                [(copy.toString()): [childIds: below ? below.collectEntries { [it.toString(), [grandchildIds: []]] } : []]] :
                [(parent.toString()): [childIds: [(copy.toString()): [grandchildIds: below*.toString()]]]]])
        }
    }

    /** Copies of app 100 and the apps below it, in tree order from COPY on, whose settings read back and take updates. */
    List<Integer> copyFamily(Object script, HubInternalGetMock hubGet, List updates = []) {
        List<Integer> from = [100] + apps.findAll { it.value.parentId == 100 }.keySet().toList()
        creates = [:]
        from.eachWithIndex { id, i -> creates[COPY + i] = apps[id].findAll { it.key != 'disabled' } + [parentId: i ? COPY : apps[id].parentId, settings: (apps[id].settings ?: [:]).collectEntries { k, v -> [k, v instanceof Map ? new LinkedHashMap(v) : v] }] }
        creates.each { id, app ->
            hubGet.register("/installedapp/statusJson/${id}".toString()) { JsonOutput.toJson([installedApp: [id: id], appSettings: rows(app)]) }
            hubGet.register("/installedapp/settings/${id}".toString()) { JsonOutput.toJson([settings: rows(app)]) }
        }
        script.metaClass._nrHandle = { Long id -> [updateSetting: { String name, Map row -> updates << [id as Integer, name, row.value]; creates[id as Integer].settings[name] = row }] }
        creates.keySet().toList()
    }

    private static List rows(Map app) { (app.settings ?: [:]).collect { [name: it.key, type: 'text'] + (it.value instanceof Map ? it.value : [value: it.value]) } }

    /** The settings the last import gave an app, name -> value. */
    Map imported(int id) { imports.last().appData[id.toString()].appSettings.collectEntries { [it.name, it.value] } }

    /** The hub's export of these apps, as plain JSON. */
    String exportJson(List ids) {
        JsonOutput.toJson([deviceReplacements: devices, appReplacements: ids.collectEntries { id ->
            Map app = apps[id as Integer], parent = apps[app.parentId]
            [id.toString(), [appTypeName: app.type, appTypeNamespace: 'hubitat', appLabel: app.name, singleInstance: app.containsKey('single') ? app.single : parent == null] +
                (parent ? [parentAppInstalledAppId: app.parentId.toString(), parentAppTypeName: parent.type] : [:])]
        }, appData: ids.collectEntries { id -> [id.toString(), [state: apps[id as Integer].state ?: [:], subscriptions: [],
            appSettings: (apps[id as Integer].settings ?: [:]).collect { [name: it.key, type: 'text', multiple: false] + (it.value instanceof Map ? it.value : [value: it.value]) }]] }])
    }

    /** An export file of one rule whose parent is Rule Machine. */
    static String exportOf(int id, String label, Map row = [:]) {
        JsonOutput.toJson([deviceReplacements: [:], appReplacements: [(id.toString()): [
            appTypeName: 'Rule-5.1', appLabel: label, parentAppInstalledAppId: '21', parentAppTypeName: 'Rule Machine'] + row], appData: [:]])
    }

    String treeJson() {
        Closure node
        node = { Integer id -> [key: "APP-${id}".toString(), data: [id: id, name: apps[id].name, type: apps[id].type, disabled: apps[id].disabled == true, user: apps[id].user == true],
                                children: apps.findAll { it.value.parentId == id }.keySet().collect { node(it) }] }
        JsonOutput.toJson([systemAppTypes: ['Rule Machine', 'Button Controllers', 'Notifications'].withIndex(1).collect { [id: it[1], name: it[0]] },
            apps: apps.findAll { it.value.parentId == null }.keySet().collect { node(it) }])
    }
}
