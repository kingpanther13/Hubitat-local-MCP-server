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
