package support

/**
 * Base class for server-tool specs. Extends HarnessSpec — the fixture maps
 * (settingsMap, childDevicesList, childAppsList) and all runtime shims
 * (state, atomicState, log, now) are already wired via HarnessSpec's
 * AppExecutor mock + userSettingValues. This class currently just exists
 * so tests can clearly express "this is a server tool spec" and we have a
 * place to add tool-test-specific helpers later.
 */
abstract class ToolSpecBase extends HarnessSpec {

    /** The hub's toDateTime: a full date and time, or a bare date read as midnight (seen live); it throws on anything else. */
    protected static Date hubToDateTime(String value) {
        value ==~ /\d{4}-\d{2}-\d{2}/ ? Date.parse('yyyy-MM-dd', value) : Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", value)
    }

    /** The hub's timeToday: today at the clock of an HH:mm or a full date and time; it throws on anything else. */
    protected static Date hubTimeToday(String value, TimeZone zone) {
        def clock = value =~ /^(?:\d{4}-(?:0\d|1[0-2])-\d{2}T)?((?:[01]?\d|2[0-3]):[0-5]\d)(?::\d{2}\.\d{3}[+-]\d{4})?$/
        if (!clock.matches()) throw new IllegalArgumentException("Unparseable time: ${value}")
        Date.parse('yyyy-MM-dd HH:mm', "${new Date().format('yyyy-MM-dd', zone)} ${clock.group(1)}", zone)
    }

    /**
     * What the App Cloner answers once it is open for sourceId: its App Status names that app, and its
     * importRule page carries the importNow button.
     */
    protected void stubClonerOpen(int clonerId, int sourceId) {
        hubGet.register("/installedapp/statusJson/${clonerId}") {
            groovy.json.JsonOutput.toJson([installedApp: [id: clonerId], appSettings: [],
                appState: [[name: 'id', value: sourceId.toString(), type: 'String']]])
        }
        hubGet.register("/installedapp/configure/json/${clonerId}/importRule") {
            groovy.json.JsonOutput.toJson([app: [id: clonerId], settings: [:], childApps: [],
                configPage: [name: 'importRule', error: null, sections: [[input: [[name: 'importNow', type: 'button', multiple: false]]]]]])
        }
    }

    /**
     * Every MRTR continuation record the server holds. They live in the app class's memory only,
     * never in atomicState.
     */
    protected Map mrtrRecords() {
        return script._writeStateMapLocked('mrtrRequests') as Map
    }

    /**
     * Run each background worker the moment it is scheduled, as a fast hub does, so a call finishes in
     * its first request. A feature that sets its own RUN_IN_MILLIS_OVERRIDE replaces this.
     */
    protected void runBackgroundWorkersAtOnce() {
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            if (call[1] in ['runMrtrSlice', 'runNativeLogFetch']) script."${call[1]}"(call[2].data as Map)
        })
    }

    /** Replace the records the server holds with copies of these, as if it had made them. */
    protected void seedMrtrRecords(Map records) {
        script._writeStateCacheInvalidate()
        script._writeStateMapLocked('mrtrRequests').putAll(script._mrtrCopyMap(records))
    }
}
