package support

/**
 * Base class for server-tool specs. Extends HarnessSpec — the fixture maps
 * (settingsMap, childDevicesList, childAppsList) and all runtime shims
 * (state, atomicState, log, now) are already wired via HarnessSpec's
 * AppExecutor mock + userSettingValues. This class holds the helpers several
 * tool specs share: the hub's date parsing, and the MRTR records and workers.
 */
abstract class ToolSpecBase extends HarnessSpec {

    /** The hub's toDateTime: a full date and time with or without milliseconds, or a bare date read as midnight (seen live); it throws on anything else. */
    protected static Date hubToDateTime(String value) {
        if (value ==~ /\d{4}-\d{2}-\d{2}/) return Date.parse('yyyy-MM-dd', value)
        // Milliseconds are optional, and the offset is Z, +0000 or +00:00 (live).
        String text = value.replaceAll(/Z$/, '+0000').replaceAll(/([+-]\d{2}):(\d{2})$/, '$1$2')
        Date.parse(text.contains('.') ? "yyyy-MM-dd'T'HH:mm:ss.SSSZ" : "yyyy-MM-dd'T'HH:mm:ssZ", text)
    }

    /** Everything a form or page reply lists to press, buttons and controls alike, with the name, value and state its controlId holds. */
    protected static List<Map> allControls(Map reply) {
        List rows = (reply.buttons ?: [:]).collectMany { title, ids -> ids.collect { [controlId: it, title: title] } } + (reply.controls ?: [])
        rows.collect { Map row ->
            List parts = row.controlId.split(/\|/, -1).collect { URLDecoder.decode(it, 'UTF-8') }
            [name: parts[0], value: parts[1], stateAttribute: parts[2] ?: null, kind: 'button'] + row
        }
    }

    /** The hub's timeToday: today at the clock of an HH:mm or a full date and time; it throws on anything else. */
    protected static Date hubTimeToday(String value, TimeZone zone) {
        def clock = value =~ /^(?:\d{4}-(?:0\d|1[0-2])-\d{2}T)?((?:[01]?\d|2[0-3]):[0-5]\d)(?::\d{2}\.\d{3}[+-]\d{4})?$/
        if (!clock.matches()) throw new IllegalArgumentException("Unparseable time: ${value}")
        Date.parse('yyyy-MM-dd HH:mm', "${new Date().format('yyyy-MM-dd', zone)} ${clock.group(1)}", zone)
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
