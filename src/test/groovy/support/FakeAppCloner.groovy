package support

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/**
 * Hubitat's App Cloner (Export/Import/Clone) as a hub answers it, from live page captures: the pages it renders, the
 * link that only the page's own HTML carries, a button that shows from the second render on, and the work a click
 * leaves for the next page GET. {@code apps} is the hub's installed-app tree: id -> [name, type, parentId, disabled].
 */
class FakeAppCloner {
    static final int CLONER = 4242
    static final int COPY = 4250
    static final String PAUSED = " <span class='text-hubitat-danger'>(Paused)</span>"

    final Map<Integer, Map> apps = [
        21 : [name: 'Rule Machine', type: 'Rule Machine', parentId: null],
        100: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]
    ]
    final List<Map> posts = []
    final List<Integer> opened = []
    final List<Integer> disabled = []
    final List<Integer> deleted = []
    /** True when the hub fails every delete. */
    boolean deleteFails = false
    int treeReads = 0

    /** The app's export, whose every backslash the cloner's page doubles; null renders none. */
    String export
    boolean asksFileName = false
    List<String> hiddenButtons = []
    boolean offersImport = true
    boolean uploadDisabled = false
    /** What the commit creates: id -> app row. Null means one copy beside the source. */
    Map<Integer, Map> creates
    /** What the page says once the create click is done, as when the hub could not import the file. */
    String answer
    /** Runs before the copy is created; a throw here means it never was. */
    Closure onCommit = {}
    /** Runs after the copy exists; a throw here is an answer the hub lost. */
    Closure afterCommit = {}
    Closure tree = { treeJson() }

    /** The app of the file whose name field the page shows; null for the file's only app. */
    Integer importedId

    private Integer source
    private Map upload
    private String clicked
    private String newName
    private boolean importPage = false
    private int importRenders = 0

    FakeAppCloner(Object script, HubInternalGetMock hubGet) {
        hubGet.register('/hub2/appsList') { treeReads++; tree.call() }
        hubGet.register("/installedapp/configure/json/${CLONER}".toString()) { mainPage() }
        hubGet.register("/installedapp/configure/json/${CLONER}/main".toString()) { mainPage() }
        hubGet.register("/installedapp/configure/json/${CLONER}/main/importRule".toString()) {
            if (clicked == 'importNow') commit()
            importRulePage()
        }
        // A copy's own page: no name setting, so its label is the one the cloner gave it.
        [COPY, COPY + 1].each { id -> hubGet.register("/installedapp/configure/json/${id}".toString()) { JsonOutput.toJson([app: [id: id], configPage: [sections: []], settings: [:]]) } }
        script.metaClass.getAppByAppId = { id -> apps[id as Integer] ? [id: id, label: apps[id as Integer].name, appType: [name: apps[id as Integer].type, namespace: 'hubitat']] : null }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            if (path.startsWith('/installedapp/forcedelete/')) {
                if (deleteFails) throw new IOException('hub busy')
                deleted << (path.split('/')[3] as Integer)
                return [status: 302, location: '/installedapp/list']
            }
            Integer target = path.substring(path.lastIndexOf('/') + 1) as Integer
            opened << target
            hubGet.register("/apps/api/${CLONER}/app/${target}".toString()) { Map params ->
                assert params == [access_token: 'cloner-secret']
                source = target
                '<html>cloner</html>'
            }
            [status: 302, location: "http://127.0.0.1/apps/api/${CLONER}/app/${target}?access_token=cloner-secret".toString(), data: '']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, Integer timeout = 420 ->
            Map body = decode(encoded)
            posts << [path: path, body: body]
            [status: 200, location: null, data: path == '/installedapp/btn' ? click(body) : submit(body)]
        }
        script.metaClass.toolSetAppDisabled = { Map args -> disabled << (args.appId as Integer); [success: true] }
    }

    static Map decode(String encoded) {
        (encoded ?: '').split('&').findAll { it }.collectEntries { pair ->
            List parts = pair.split('=', 2) as List
            [java.net.URLDecoder.decode(parts[0], 'UTF-8'), java.net.URLDecoder.decode(parts.size() > 1 ? parts[1] : '', 'UTF-8')]
        }
    }

    /** An App Cloner export of one rule whose parent is Rule Machine. */
    static String exportOf(int id, String label, Map row = [:]) {
        JsonOutput.toJson([deviceReplacements: [:], appReplacements: [(id.toString()): [
            appTypeName: 'Rule-5.1', appLabel: label, parentAppInstalledAppId: '21', parentAppTypeName: 'Rule Machine'] + row], appData: [:]])
    }

    List clicks(String name) { posts.findAll { it.path == '/installedapp/btn' && it.body.name == name } }

    List submits(String field) { posts.findAll { it.path == '/installedapp/update/json' && it.body.containsKey(field) }*.body*.get(field) }

    String treeJson() {
        Closure node
        node = { Integer id -> [key: "APP-${id}".toString(), data: [id: id, name: apps[id].name, type: apps[id].type, disabled: apps[id].disabled == true],
                                children: apps.findAll { it.value.parentId == id }.keySet().collect { node(it) }] }
        JsonOutput.toJson([apps: apps.findAll { it.value.parentId == null }.keySet().collect { node(it) }])
    }

    private String click(Map body) {
        assert body.id == CLONER.toString()
        clicked = body.name
        '{"status":"success"}'
    }

    private String submit(Map body) {
        assert body.id == CLONER.toString()
        if (body.containsKey('settings[ruleUpload]')) {
            upload = new JsonSlurper().parseText(body['settings[ruleUpload]']) as Map
            return mainPage()
        }
        if (body.containsKey('settings[fileName]')) { asksFileName = false; return mainPage() }
        if (body.containsKey("settings[newName${copied()}]".toString())) newName = body["settings[newName${copied()}]".toString()]
        if (body.containsKey('_action_href_name|importRule|55')) importPage = true
        assert importPage
        importRulePage()
    }

    private Integer copied() { upload ? importedId ?: (upload.appReplacements.keySet().first() as Integer) : source }

    private void commit() {
        clicked = null
        onCommit.call()
        Map row = upload ? upload.appReplacements.values().first() as Map : [appTypeName: apps[source].type, appLabel: apps[source].name]
        apps.putAll(creates != null ? creates : [(COPY): [name: newName ?: row.appLabel, type: row.appTypeName, parentId: 21]])
        afterCommit.call()
    }

    private String mainPage() {
        boolean copying = clicked == 'cloneRuleButton' || upload
        List inputs = copying ? [[name: 'cancelUpload', type: 'button', title: 'Cancel']] : [
            [name: 'exportRuleButton', type: 'button', title: 'Export'],
            [name: 'ruleUpload', type: 'file-text', title: 'Import Apps', submitOnChange: true, disabled: uploadDisabled],
            [name: 'cloneRuleButton', type: 'button', title: 'Clone']]
        if (clicked == 'exportRuleButton') {
            if (asksFileName) inputs.add(0, [name: 'fileName', type: 'text', title: 'File name for download', submitOnChange: true])
            else if (export != null) inputs.add(0, [name: 'ruledownload', type: 'download-text', title: 'Download', filename: 'x.txt', filecontent: export.replace('\\', '\\\\')])
        }
        List body = copying && offersImport ? [[element: 'paragraph', type: 'paragraph', title: '', description:
            "<div><input type='hidden' name='params_for_action_href_name|importRule|55' value=''></input><button type='button' name='_action_href_name|importRule|55' class='submitOnChange'>Clone ...</button></div>".toString()]] : []
        page('main', '%5B%5D', inputs.findAll { !(it.name in hiddenButtons) }, body)
    }

    private String importRulePage() {
        String label = upload ? upload.appReplacements.values().first().appLabel : apps[source].name
        List inputs = [[name: "newName${copied()}".toString(), type: 'text', title: 'Edit cloned app name', defaultValue: "${label} clone".toString(), submitOnChange: true]]
        if (++importRenders > 1) inputs << [name: 'importNow', type: 'button', title: 'Clone']
        page('importRule', '%5B%22main%22%5D', inputs.findAll { !(it.name in hiddenButtons) },
            answer && creates != null && importRenders > 2 ? [[element: 'paragraph', type: 'paragraph', title: '', description: answer]] : [])
    }

    private static String page(String name, String trail, List inputs, List body) {
        List rendered = inputs.collect { [element: 'input', multiple: false, required: false] + it }
        JsonOutput.toJson([app: [id: CLONER, version: 1, name: 'Export/Import/Clone'], pageBreadcrumbs: trail, settings: [:], childApps: [],
            configPage: [name: name, title: null, install: name == 'main', error: null, sections: [[title: '', input: rendered, body: body + rendered]]]])
    }
}
