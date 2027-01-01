package support

import me.biocomp.hubitat_ci.api.app_api.AppExecutor
import me.biocomp.hubitat_ci.app.HubitatAppSandbox
import me.biocomp.hubitat_ci.app.HubitatAppScript
import me.biocomp.hubitat_ci.validation.Flags
import spock.lang.Shared
import spock.lang.Specification

/**
 * Base class for server-side specs. Loads the real Groovy app file into a
 * HubitatCI sandbox ONCE per JVM (first subclass's {@code setupSpec} fires
 * the compile, the result is cached as {@code SHARED_SCRIPT} for every
 * subsequent subclass to reuse). Every spec's {@code setupSpec} then builds
 * a fresh {@code AppExecutor} Mock and reflectively rebinds it onto
 * {@code SHARED_SCRIPT.api} via {@code API_FIELD}; per-test {@code setup}
 * clears the JVM-shared fixture collections and wipes both metaClass
 * levels so subclass-installed overrides don't leak across specs.
 *
 * Sandbox parse + AST + compile is multi-second on the large server file
 * and used to fire once per spec class — amortising it across every
 * subclass in the JVM is the dominant suite-time win.
 *
 * Isolation contract: subclasses interact with the same set of protected
 * fields as before ({@code script}, {@code appExecutor}, {@code stateMap},
 * {@code atomicStateMap}, {@code settingsMap}, {@code childDevicesList},
 * {@code childAppsList}, {@code mockChildAppForCreate}, {@code hubGet}).
 * Collection fields are JVM-static singletons (the {@code SHARED_*}
 * constants), aliased into each spec instance via {@code @Shared}; their
 * contents reset between features so any closure, delegate or metaClass
 * hook set up at compile time continues to see the current test's state
 * through the live map/list.
 *
 * Uses {@code sandbox.run()} with an explicit {@link PassThroughAppValidator}
 * (not {@code sandbox.compile()}) for two reasons:
 *
 * 1. {@code PassThroughAppValidator} swaps in {@code PassThroughSandboxClassLoader}
 *    so sandbox-loaded script references to {@code hubitat.helper.RMUtils} /
 *    {@code NetworkUtils} resolve to our literal-named main-source-set stubs
 *    instead of failing the JVM's §5.3.5 name-equality check against
 *    eighty20results' remapped {@code common_api.RMUtils}. Without this, any
 *    sandbox-compiled spec that calls into {@code hubitat.helper.*} (e.g. PR
 *    #79's {@code manage_rule_machine} gateway tools) throws NCDFE at runtime.
 * 2. {@code sandbox.compile()} eagerly adds {@code DontRunScript} to
 *    {@code validationFlags}, which flips {@code readValidator}'s precedence
 *    and silently discards the {@code validator:} option — so even if we pass
 *    {@code validator: new PassThroughAppValidator(...)}, {@code compile()}
 *    throws it away. {@code sandbox.run()} preserves the validator; we include
 *    {@code Flags.DontRunScript} in the validator's own flag set to keep
 *    {@code setupImpl} from invoking {@code script.run()}.
 *
 * {@code settings} is wired via userSettingValues (AppPreferencesReader
 * holds onto the Map reference from the {@code sandbox.run()} call, so
 * clearing and re-populating {@code settingsMap} from a spec's
 * {@code given:} block updates what {@code script.settings.foo} sees).
 * {@code getState}/{@code getAtomicState}/{@code getChildDevices}/
 * {@code now}/{@code getLog} are wired through the AppExecutor mock —
 * eighty20results' AppChildExecutor leaves these on the {@code @Delegate}
 * path to the supplied AppExecutor. Stubs on the shared mock return the
 * stable collection references, so clearing the collections each test
 * gives each feature a fresh view. {@code hubInternalGet} isn't on
 * AppExecutor's interface so it's metaclass-injected on the script.
 *
 * {@code addChildApp} and {@code getChildApps} can't be intercepted via
 * the AppExecutor mock: eighty20results' AppChildExecutor excludes both
 * from its {@code @Delegate} chain, and HubitatAppScript defines concrete
 * methods for each that route through private closure fields
 * ({@code childAppFactory}, {@code childAppAccessor}). Per-instance
 * metaClass overrides on those concrete superclass methods are skipped
 * by the script body's intra-class dispatch (verified empirically —
 * metaClass.addChildApp was bypassed in PR #100's first CI run). Instead,
 * we reflect into the private closure fields on HubitatAppScript and
 * replace them with test closures so the script's own
 * {@code addChildApp} / {@code getChildApps} / {@code getChildAppById}
 * implementations route to the spec's fixture maps.
 *
 * {@code childAppResolver} is still supplied so eighty20results' options
 * validator accepts the sandbox options; its closure body throws
 * {@code IllegalStateException} instead of returning null, because the
 * replacement {@code childAppFactory} should short-circuit before any
 * real child-script resolution ever happens — if it fires, that's a
 * loud signal the harness needs updating for an eighty20results API
 * change.
 */
abstract class HarnessSpec extends Specification {
    // Per-JVM cache for the compiled script. sandbox.run() (parse + AST
    // + compile) is multi-second on the large server file and used to
    // fire once per spec class — amortising it across every subclass
    // is the dominant test-suite speedup.
    //
    // The AppExecutor Mock is built fresh per spec class (Spock 2.x
    // ties Mocks to their creating Spec's MockController via thread-
    // local registration in setupSpec, so a Mock created by spec A
    // has no controller wired up when spec B's setupSpec runs and
    // re-stubbing on it would no-op). Each spec's setupSpec builds
    // its own Mock and reflectively rebinds it onto SHARED_SCRIPT.api.
    // The script's userSettingsMap / preferencesReader wiring (bound
    // at sandbox.run time using the JVM-shared SHARED_SETTINGS_MAP)
    // stays valid because the Map reference is the same across specs.
    private static HubitatAppScript SHARED_SCRIPT
    private static final Object COMPILE_LOCK = new Object()
    private static final java.lang.reflect.Field API_FIELD = {
        def f = HubitatAppScript.getDeclaredField('api')
        f.accessible = true
        f
    }()
    private static final PermissiveLog SHARED_LOG = new PermissiveLog()
    private static final Map SHARED_STATE_MAP = [:]
    private static final Map SHARED_ATOMIC_STATE_MAP = new TestAtomicState()
    // Must be non-empty at sandbox.run() time — HubitatCI's
    // readUserSettingValues does a Groovy truthy check on the passed map
    // and silently swaps in a fresh empty Map when it's empty, breaking
    // the shared reference that specs rely on to mutate settings from
    // their given: blocks. setup() restores this seed entry after
    // clearing so every test starts from the same baseline.
    private static final Map SHARED_SETTINGS_MAP = [selectedDevices: []]
    private static final List SHARED_CHILD_DEVICES_LIST = []
    private static final List SHARED_CHILD_APPS_LIST = []
    private static final HubInternalGetMock SHARED_HUB_GET = new HubInternalGetMock()
    private static final McpRequestDriver SHARED_MCP_DRIVER = new McpRequestDriver()
    private static final List SHARED_RUN_IN_CALLS = java.util.Collections.synchronizedList([])
    private static final List SHARED_RUN_IN_MILLIS_CALLS = java.util.Collections.synchronizedList([])
    // On a hub the backup index is a File Manager file; specs see its JSON text here
    // (json == null: no index file; readError set: the listed file cannot be read).
    // BackupIndexFileSpec drives the real file path.
    private static final Map SHARED_BACKUP_INDEX_STORE = [:]
    static final String EMPTY_BACKUP_INDEX_JSON = '{"version":1,"entries":{}}'

    // Records parent-app unsubscribe() calls. A `1 * appExecutor.unsubscribe()`
    // cardinality check from a then-block doesn't fire reliably on the @Shared
    // AppExecutor mock (see RuleHarnessSpec's note), so route the call through this
    // counter and assert on it; lifecycle specs reset it in given: with .set(0).
    protected static final java.util.concurrent.atomic.AtomicInteger UNSUBSCRIBE_CALL_COUNT = new java.util.concurrent.atomic.AtomicInteger(0)

    // Overridable virtual clock for time-sensitive poll/debounce specs. The base
    // appExecutor.now() interaction reads this: null (default, reset every setup) yields
    // the fixed 1234567890000L; a spec that needs now() to advance assigns a closure
    // returning the current virtual time. A `_ * now() >>` interaction declared at Mock
    // creation cannot be overridden by a stubbing in a feature method's given: block, so
    // an indirection through this holder is how a spec advances the clock without a brittle
    // metaClass/interaction-scope dance. Holds a Closure<Long> or null.
    // A single static holder is safe under the current single-fork test config
    // (maxParallelForks=1); if specs ever run in parallel this would need to be a ThreadLocal.
    protected static final java.util.concurrent.atomic.AtomicReference NOW_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)
    // Optional per-feature pause seam. HubitatAppScript.pauseExecution delegates
    // directly to AppExecutor, so a script metaClass override does not reliably
    // intercept compiled peer instances.
    protected static final java.util.concurrent.atomic.AtomicReference PAUSE_EXECUTION_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)
    // Optional sendLocationEvent seam, for the same reason: a spec assigns a closure taking the event Map.
    protected static final java.util.concurrent.atomic.AtomicReference SEND_LOCATION_EVENT_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)
    // Optional getLocationEventsSince seam: a closure taking the argument list and returning events, newest first.
    protected static final java.util.concurrent.atomic.AtomicReference LOCATION_EVENTS_SINCE_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)
    // Optional getLocationVariableValues seam: a closure taking the variable's name.
    protected static final java.util.concurrent.atomic.AtomicReference LOCATION_VARIABLE_VALUES_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)
    // Optional per-feature runIn seam. Kept beside NOW_OVERRIDE because both are
    // execution-boundary controls used by concurrency specs; null preserves the
    // normal recorder behavior for every other feature.
    // One holder per scheduling API: the closure sees only the argument list, so a
    // single shared holder would let a runIn override swallow runInMillis schedules
    // (and vice versa) and a delay-unit regression would pass unnoticed.
    protected static final java.util.concurrent.atomic.AtomicReference RUN_IN_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)
    protected static final java.util.concurrent.atomic.AtomicReference RUN_IN_MILLIS_OVERRIDE = new java.util.concurrent.atomic.AtomicReference(null)

    @Shared protected AppExecutor appExecutor
    // Every runIn(delay, handler[, opts]) the script scheduled this test, newest last.
    // Static-backed like the other fixtures so the stub closure built in setupSpec and the
    // spec reading it always reach the same list. The ci/groovy2x-spock lane overrides this
    // file with its own scaffold copy, so a recorder added to one is invisible to the other --
    // keep the two in lockstep.
    @Shared protected final List<List<Object>> runInCalls = SHARED_RUN_IN_CALLS
    @Shared protected final List<List<Object>> runInMillisCalls = SHARED_RUN_IN_MILLIS_CALLS
    @Shared protected script
    @Shared protected final Map stateMap = SHARED_STATE_MAP
    @Shared protected final Map atomicStateMap = SHARED_ATOMIC_STATE_MAP
    @Shared protected final Map backupIndexStore = SHARED_BACKUP_INDEX_STORE
    @Shared protected final Map settingsMap = SHARED_SETTINGS_MAP
    @Shared protected final List childDevicesList = SHARED_CHILD_DEVICES_LIST
    @Shared protected final List childAppsList = SHARED_CHILD_APPS_LIST
    @Shared protected final HubInternalGetMock hubGet = SHARED_HUB_GET
    // Drives handleMcpRequest end-to-end: push a JSON body, let the
    // script's `request.JSON` resolve through here, capture the script's
    // `render(...)` call. Reset between features via mcpDriver.reset();
    // the instance reference stays stable across the JVM so wire-ups
    // installed against it remain valid.
    @Shared protected final McpRequestDriver mcpDriver = SHARED_MCP_DRIVER

    // Per-test fixture — specs assign in given: blocks to drive
    // addChildApp's return value. Not @Shared: wireScriptOverrides() runs
    // in setup() each test, so the reflective childAppFactory closure
    // captures the current feature instance and reads this field from it.
    protected def mockChildAppForCreate

    // Parsed once per JVM from the vendored main.js.
    private static Map uiPageRules

    def setupSpec() {
        appExecutor = buildAppExecutorMock()
        // build.gradle pins maxParallelForks=1 and Spock's default test
        // ordering is sequential, so contention here is theoretical
        // today. The synchronized block keeps the cache correct if a
        // future config change ever enables parallel forks/threads
        // within one JVM.
        synchronized (COMPILE_LOCK) {
            if (SHARED_SCRIPT == null) {
                compileSharedScript()
            }
            // The first spec too: sandbox.run() leaves HubitatCI's readers in front of the mock.
            rebindApi(appExecutor)
        }
        script = SHARED_SCRIPT
    }

    private void rebindApi(AppExecutor mock) {
        try {
            API_FIELD.set(SHARED_SCRIPT, mock)
        } catch (Throwable t) {
            // Loud, contextual failure. If eighty20results renames or
            // re-types HubitatAppScript.api on an upgrade, the static
            // initializer for API_FIELD will throw at class-load time
            // (which surfaces clearly). But if the field exists with a
            // different shape (final modifier, incompatible type, etc.),
            // .set() fails here, in a spec's setupSpec, so a maintainer
            // needs a hint to look at HarnessSpec rather than their own spec.
            throw new IllegalStateException(
                "Failed to rebind AppExecutor on cached SHARED_SCRIPT for " +
                "${this.class.simpleName}. An eighty20results upgrade may have " +
                "changed HubitatAppScript.api field shape; see HarnessSpec " +
                "for the rebind contract.", t)
        }
    }

    private AppExecutor buildAppExecutorMock() {
        // Don't add `getApp() >> X` here — several specs (e.g. ToolManageLogsSpec,
        // ToolUpdateMcpSettingsSpec, AppLifecycleMigrationSpec) layer their own
        // additive `appExecutor.getApp() >> sharedAppStub` in setupSpec. The
        // Mock is per-spec, so stacking would happen WITHIN one spec (base
        // stub here + additive stub in subclass), and Spock's resolution order
        // between the two is version-dependent. To find current consumers if
        // the list above goes stale, grep `appExecutor.getApp() >>` under
        // src/test/groovy/.
        def mock = Mock(AppExecutor) {
            _ * getState() >> SHARED_STATE_MAP
            _ * getAtomicState() >> SHARED_ATOMIC_STATE_MAP
            _ * getChildDevices() >> SHARED_CHILD_DEVICES_LIST
            _ * now() >> { def ov = NOW_OVERRIDE.get(); ov != null ? (ov.call() as Long) : 1234567890000L }
            _ * getLog() >> SHARED_LOG
            // Script delegates `settings` reads to api.getSettings(). When we
            // rebind api per spec, we have to stub this explicitly — the
            // sandbox.run() path that normally wires it only runs on the
            // first spec.
            _ * getSettings() >> SHARED_SETTINGS_MAP
        }
        // render(Map) is declared on AppExecutor — class-2 of the dispatch
        // cheat sheet. Install a permanent dispatcher stub that routes every
        // render call into the McpRequestDriver, where specs can read back
        // the captured status/contentType/data. Script code like
        // `return render(...)` still gets a value back (the driver returns
        // the same Map). Without this, `handleMcpRequest()` short-circuits
        // with MissingMethodException inside the Mock's @Delegate chain.
        mock.render(_) >> { args -> SHARED_MCP_DRIVER.captureRender(args[0] as Map) }
        // No-arg render() isn't used by any production path today, but
        // AppExecutor declares both overloads. Fail loudly if a future
        // handler picks up the no-arg form — silent default (null return,
        // no capture) would leave parseResponseJson reading the *previous*
        // test's state, which is exactly the kind of cross-test leak this
        // harness is built to prevent.
        mock.render() >> {
            throw new IllegalStateException(
                "No-arg render() is not wired into McpRequestDriver. If a new " +
                "handler path needs it, extend the driver to capture the no-arg " +
                "call and relax this stub. See src/test/groovy/support/HarnessSpec.groovy.")
        }
        // Record unsubscribe() so lifecycle specs (e.g. initialize) can assert it.
        mock.unsubscribe() >> { UNSUBSCRIBE_CALL_COUNT.incrementAndGet() }
        mock.pauseExecution(_) >> { args ->
            def ov = PAUSE_EXECUTION_OVERRIDE.get()
            if (ov != null) ov.call(args[0] as Long)
        }
        mock.getLocationEventsSince(*_) >> { args ->
            def ov = LOCATION_EVENTS_SINCE_OVERRIDE.get()
            return ov != null ? ov.call(args as List) : []
        }
        mock.getLocationVariableValues(_) >> { args -> LOCATION_VARIABLE_VALUES_OVERRIDE.get()?.call(args[0]) }
        mock.sendLocationEvent(_) >> { args ->
            def ov = SEND_LOCATION_EVENT_OVERRIDE.get()
            if (ov != null) ov.call(args[0] as Map)
        }
        // HubitatCI's own dynamicPage returns null, so the app's page methods run against these.
        def pages = new PageDsl()
        mock.dynamicPage(_, _) >> { args -> pages.dynamicPage(args[0] as Map, args[1] as Closure) }
        mock.section(*_) >> { args -> pages.section(args as List) }
        mock.input(*_) >> { args -> pages.input(args as List) }
        mock.paragraph(*_) >> { args -> pages.paragraph(args as List) }
        // Attached HERE with the other permanent stubs: one added from a later setupSpec does
        // not reliably take, and runIn is an AppExecutor method, so a script.metaClass override
        // never intercepts it.
        mock.runIn(*_) >> { args ->
            def ov = RUN_IN_OVERRIDE.get()
            if (ov != null) return ov.call(args as List)
            SHARED_RUN_IN_CALLS << (args as List)
        }
        mock.runInMillis(*_) >> { args ->
            def ov = RUN_IN_MILLIS_OVERRIDE.get()
            if (ov != null) return ov.call(args as List)
            SHARED_RUN_IN_MILLIS_CALLS << (args as List)
        }
        return mock
    }

    private void compileSharedScript() {
        // Resolve Hubitat `#include namespace.Name` directives the way the hub does before parse
        // (issue #209): the raw file's `#include` lines are not valid Groovy, so compile the
        // hub-equivalent inlined source. No-op when the file carries no #include.
        File appFile = new File('hubitat-mcp-server.groovy')
        String resolvedSource = IncludeResolver.resolve(
            appFile.getText('UTF-8'), new File(appFile.absoluteFile.parentFile, 'libraries'))
        def sandbox = new HubitatAppSandbox(resolvedSource)
        def validator = new PassThroughAppValidator([
            Flags.DontValidatePreferences,
            Flags.DontValidateDefinition,
            Flags.DontRestrictGroovy,
            Flags.DontRunScript
        ])
        SHARED_SCRIPT = sandbox.run(
            api: appExecutor,
            userSettingValues: SHARED_SETTINGS_MAP,
            childAppResolver: { String ns, String name ->
                throw new IllegalStateException(
                    "childAppResolver fired for ${ns}:${name} — HarnessSpec's " +
                    "reflective childAppFactory replacement should have short-circuited " +
                    "first. Check that factoryField.set() succeeded.")
            } as Closure,
            validator: validator
        )
        SHARED_MCP_DRIVER.boundScript = SHARED_SCRIPT
    }

    def setup() {
        // Reset every mutable fixture before each feature. Collections
        // keep their identity (the AppExecutor mock's stubs captured
        // references in setupSpec), so clear-and-repopulate rather than
        // reassign.
        runInCalls.clear()
        runInMillisCalls.clear()
        stateMap.clear()
        atomicStateMap.clear()
        // Exact terminal evidence serves scheduled-worker observation and defensive
        // cache-reload repair. The shared compiled script and fixed test clock would
        // otherwise retain this class-static evidence across features.
        (scriptStaticField('MRTR_TERMINAL_EVIDENCE') as Map).clear()
        // Ordinary-write leases are class-static only -- nothing in atomicState mirrors
        // them, so a feature that reserves without releasing would otherwise hand the
        // next feature a write slot that is already spent.
        (scriptStaticField('WRITE_REQUEST_LEASES') as Map).clear()
        // The liveness set gates BOTH sweeps: a lease or MRTR record whose id is still
        // "live" is retained past its TTL. Leaving it populated across features made the
        // aged-out paths unreachable in tests -- the sweep could never observe a lease
        // that outlived its execution, which is the exact case those sweeps exist for.
        (scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set).clear()
        // Queued slice payloads are class-static too; a leftover item would let a later
        // feature's sweep or cleanup observe work it never scheduled.
        (scriptStaticField('MRTR_WORK_ITEMS') as Map).clear()
        (scriptStaticField('MRTR_CLEANUP_SCHEDULES') as Map).clear()
        (scriptStaticField('MRTR_CLEANUP_CHECK_AT') as Map).clear()
        (scriptStaticField('TOOL_SEARCH_INDEX') as Map).clear()
        (scriptStaticField('TOOL_METADATA_CACHE') as Map).clear()
        (scriptStaticField('RETIRED_TOOL_STATE_CLEANED') as Set).clear()
        (scriptStaticField('HUB_SECURITY_CHECKED') as Set).clear()
        (scriptStaticField('HUB_SECURITY_RETRY_AT') as Map).clear()
        (scriptStaticField('LATEST_VERSION_SEEN') as Map).clear()
        (scriptStaticField('HEADERS_READABLE_SEEN') as Map).clear()
        (scriptStaticField('RETIRED_TOOL_STATE_RETRY_AT') as Map).clear()
        (scriptStaticField('CAPTURE_STORES') as Map).clear()
        (scriptStaticField('LOGS_JSON_SNAPSHOT') as Map).clear()
        // The per-app load limiter guard's estimate, latches and threshold.
        (scriptStaticField('LOAD_GUARD') as Map).clear()
        script.requestStartedAt = null
        (scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map).clear()
        (scriptStaticField('DEVICE_READ_SNAPSHOTS') as Map).clear()
        (scriptStaticField('DEBUG_LOG_BUFFERS') as Map).clear()
        // Committed backup/recovery views must not leak between test app instances.
        (scriptStaticField('ITEM_BACKUP_MANIFESTS') as Map).clear()
        (scriptStaticField('ITEM_BACKUP_LEGACY_PENDING') as Set).clear()
        (scriptStaticField('ITEM_BACKUP_BUDGET_WARNED') as Set).clear()
        backupIndexStore.clear()
        backupIndexStore.json = EMPTY_BACKUP_INDEX_JSON
        // The hub's last returned pageBreadcrumbs trail per app; a leftover entry would steer a later
        // feature's submit off the caller's fallback trail.
        (scriptStaticField('HUB_PAGE_BREADCRUMBS') as Map).clear()
        // The corpus fingerprint memo is a scalar, so it needs a set rather than a clear.
        // A leftover value would make a later spec's search read a warm key for a catalog
        // that spec had already changed.
        def corpusFpField = script.getClass().getDeclaredField('TOOL_SEARCH_CORPUS_FP')
        corpusFpField.accessible = true
        corpusFpField.set(null, null)
        // Specs start with setup current, so dispatch does not run initialize(); the setup-refresh
        // specs clear it themselves.
        def setupField = script.getClass().getDeclaredField('SETUP_CURRENT')
        setupField.accessible = true
        setupField.set(null, true)
        def setupRetryField = script.getClass().getDeclaredField('SETUP_RETRY_AT')
        setupRetryField.accessible = true
        setupRetryField.set(null, 0L)
        // The write-reservation machinery serves mrtrRequests / packageDeployInFlight
        // from a class-static snapshot of atomicState. Clearing atomicStateMap above
        // without this would leave the previous feature's snapshot as the read path --
        // the same reload the hub gets from a recompile/restart.
        script._writeStateCacheInvalidate()
        settingsMap.clear()
        settingsMap.selectedDevices = []
        // The issue #299 best-practice gate ships ON (settings.enableMandatoryBPS != false), which
        // would block every keyless write tool the specs exercise. Pin it OFF by default here --
        // analogous to the e2e env setup -- so unconcerned write specs run; ExecuteToolMandatoryBpsGateSpec
        // removes/sets it explicitly to test the gate (including the default-ON behaviour).
        settingsMap.enableMandatoryBPS = false
        // CI matrix dispatch-mode dimension: when set, forces useGateways
        // default per-test. Tests that explicitly pin useGateways in given:
        // still win (the given: assignment overrides).
        def defaultGateways = System.getProperty('harness.useGateways')
        if (defaultGateways != null) {
            settingsMap.useGateways = (defaultGateways == 'true')
        }
        childDevicesList.clear()
        childAppsList.clear()
        hubGet.reset()
        mcpDriver.reset()
        // Drop any per-test virtual-clock override so now() returns the fixed default
        // for every spec that doesn't opt in (prevents clock leakage across features).
        NOW_OVERRIDE.set(null)
        PAUSE_EXECUTION_OVERRIDE.set(null)
        SEND_LOCATION_EVENT_OVERRIDE.set(null)
        LOCATION_EVENTS_SINCE_OVERRIDE.set(null)
        LOCATION_VARIABLE_VALUES_OVERRIDE.set(null)
        RUN_IN_OVERRIDE.set(null)
        RUN_IN_MILLIS_OVERRIDE.set(null)
        // Drop any per-test metaClass writes installed on the shared
        // script by previous features (e.g. individual specs' given:
        // blocks that do `script.metaClass.getRooms = { ... }`).
        // Without this the @Shared script would carry accumulated
        // overrides into the next feature, making tests order-dependent.
        // The standard hooks installed by wireScriptOverrides() below are
        // re-applied immediately so they're always present.
        //
        // Both removals matter when SHARED_SCRIPT is reused across spec
        // classes: removeMetaClass(class) clears the class-level
        // ExpandoMetaClass, and script.setMetaClass(null) clears the
        // per-instance one. Tests that do `script.metaClass.mcpLog = ...`
        // attach to the per-instance EMC; without the second wipe, the
        // closure (which captured the previous spec's local list) keeps
        // intercepting calls in subsequent specs.
        GroovySystem.metaClassRegistry.removeMetaClass(script.getClass())
        script.setMetaClass(null)
        checkMetaClassClean(script, 'HarnessSpec')
        // Re-run metaClass + reflective wires in setup (not setupSpec) so
        // closures capture the *current* Specification instance. This lets
        // subclasses override wireScriptOverrides() with closures that
        // reference non-@Shared spec fields (e.g. per-feature stubs) and
        // still see their own test's values.
        wireScriptOverrides()
    }

    /**
     * The app's class-static fields, which no public method exposes. A recompile is the
     * only thing that clears them on a hub, so setup() stands in for that boundary — and
     * a spec needs the same reach to model an execution that died before its finally.
     */
    protected Object scriptStaticField(String fieldName) {
        def f = script.getClass().getDeclaredField(fieldName)
        f.accessible = true
        return f.get(null)
    }

    protected void seedDebugLogHistory(Map history) {
        def config = [logLevel: history.config?.logLevel ?: 'error', maxEntries: 100]
        stateMap.debugLogs = [config: config]
        def buffer = script.initDebugLogs()
        synchronized (buffer) {
            buffer.config = config
            buffer.entries = []
            (history.entries ?: []).eachWithIndex { entry, index ->
                script._appendDebugLogRecord(buffer, script._debugLogRecord(entry, "fixture-${index}".toString()))
            }
            buffer.hydrated = true
        }
    }

    /**
     * Create another execution instance of the already compiled app class.
     * Hubitat gives concurrent executions distinct script instances; the
     * inherited initializer copies the same AppExecutor and therefore the same
     * atomicState backing while class-static fields remain genuinely shared.
     *
     * The peer gets only the standard harness wires, NOT a subclass's
     * {@code wireScriptOverrides()} additions — those land on {@code script}
     * alone, so a spec that stubs a surface there must stub it on the peer too
     * rather than assume parity.
     */
    protected Object newCompiledScriptInstance() {
        HubitatAppScript peer = script.getClass().getDeclaredConstructor().newInstance() as HubitatAppScript
        peer.initializeFromParent(script as HubitatAppScript)
        wireInstanceOverrides(peer)
        return peer
    }

    protected Object newCompiledScriptInstance(Map context) {
        def peer = newCompiledScriptInstance()
        def inheritedApi = appExecutor
        def peerApi = Mock(AppExecutor) {
            _ * getApp() >> context.app
            _ * getState() >> { context.state instanceof Closure ? context.state.call() : context.state }
            _ * getAtomicState() >> { context.atomicState instanceof Closure ? context.atomicState.call() : context.atomicState }
            _ * getSettings() >> { inheritedApi.getSettings() }
            _ * now() >> { inheritedApi.now() }
            _ * runIn(*_) >> { args -> inheritedApi.runIn(*args) }
            _ * getLog() >> { context.containsKey('log') ? context.log : inheritedApi.getLog() }
        }
        // These accessors are delegated concrete methods; EMC overrides are unreliable.
        API_FIELD.set(peer, peerApi)
        return peer
    }

    /**
     * Strict-mode invariant check: after both metaClass wipes, before any
     * harness re-installs, the script's metaClass should have no per-
     * instance ExpandoMetaClass entries left over from prior tests. Off by
     * default (saves a small per-test cost); enable with
     * `-PharnessStrictMetaClass=true` when chasing a metaClass-leak
     * regression. Loud failure pinpoints which dynamic surface escaped the
     * wipe so future maintainers can extend setup() rather than archaeology
     * a flaky cross-spec test.
     *
     * Static so {@link StrictMetaClassCheckSpec} can exercise the failure
     * path directly without standing up a full Spec lifecycle.
     */
    static void checkMetaClassClean(Object scriptInstance, String specName) {
        if (System.getProperty('harnessStrictMetaClass') != 'true') return
        // `getMetaClass()` returns a HandleMetaClass wrapper (a
        // DelegatingMetaClass) for objects whose metaClass has been
        // touched via the DSL; unwrap to the underlying ExpandoMetaClass
        // before inspecting expando entries. Without this unwrap the
        // instanceof check returns false on real script instances and
        // the strict assertion silently no-ops — exactly the failure
        // mode this helper exists to surface.
        def mc = scriptInstance.getMetaClass()
        while (mc instanceof groovy.lang.DelegatingMetaClass) {
            mc = mc.getAdaptee()
        }
        // ExpandoMetaClass extends MetaClassImpl, so check EMC first.
        if (mc instanceof ExpandoMetaClass) {
            // fall through to expando-entry inspection
        } else if (mc instanceof groovy.lang.MetaClassImpl) {
            // Pristine default — no per-instance EMC was ever attached
            // because nothing did `script.metaClass.X = closure`. Safe.
            return
        } else {
            // Something else entirely — a future Groovy upgrade or an
            // eighty20results-installed custom MetaClass. We can't
            // introspect it for leaks, so fail loudly rather than
            // silently passing (the silent-no-op trap this helper
            // exists to avoid).
            throw new IllegalStateException(
                "Unexpected metaClass type ${mc.getClass().name} after dual wipe in ${specName}.setup(). " +
                "checkMetaClassClean only knows how to introspect ExpandoMetaClass and the default " +
                "MetaClassImpl. Extend the helper for the new shape, or strict-mode silently no-ops.")
        }
        def methods = mc.expandoMethods
        def props = mc.expandoProperties
        if (!methods.isEmpty() || !props.isEmpty()) {
            throw new IllegalStateException(
                "Per-instance metaClass not clean after dual wipe in ${specName}.setup(). " +
                "Surviving expando methods=${methods*.name}, expando properties=${props*.name}. " +
                "Some override escaped both removeMetaClass(class) and setMetaClass(null) — " +
                "likely set on a supertype (HubitatAppScript.metaClass.X instead of " +
                "script.metaClass.X) or via a static holder. Extend setup() to cover the " +
                "new surface.")
        }
    }

    protected void wireScriptOverrides() {
        wireInstanceOverrides(script)
    }

    /** false runs the real index file read/write through downloadHubFile/uploadHubFile. */
    protected boolean stubBackupIndexStore() { true }

    /** The persisted backup index entries (the index file's content), or null with no file. */
    protected Map getBackupIndex() {
        String json = backupIndexStore.json
        if (json == null) return null
        return (new groovy.json.JsonSlurper().parseText(json) as Map).entries as Map
    }

    /** Replace the persisted backup index, as a file another app version wrote. */
    protected void setBackupIndex(Map entries) {
        backupIndexStore.json = entries == null ? null : groovy.json.JsonOutput.toJson([version: 1, entries: entries])
    }

    private void wireInstanceOverrides(Object target) {
        def hubGetRef = hubGet
        def childAppsRef = childAppsList
        def self = this
        // `request` resolution inside the script: HubitatAppScript has an
        // @CompileStatic `getProperty(String)` override that short-circuits
        // the name "request" to `injectedMappingHandlerData['request']`
        // (verified via `javap -c` on HubitatAppScript.class — falls
        // through to MOP lookup only when that map itself is null, not
        // when the map is non-null and missing the 'request' key).
        // metaClass hooks are never consulted for this name, so the
        // McpRequestDriver's stable ScriptRequestProxy instance is
        // installed directly into that private field. The proxy reads
        // driver state at each getJSON() access, so tests can call
        // pushBody / pushBodyThrowing from their given: block and have
        // the change take effect without re-running this wire step.
        // wireScriptOverrides() runs in setup() each test (not in
        // setupSpec()) because setup() wipes the script's metaClass;
        // the reflective write here survives that wipe and is idempotent
        // against the stable proxy instance.
        wireRequestProxy(target)
        // hubInternalGet has no declaration on HubitatAppScript — it's
        // pure dynamic Groovy resolved through metaClass, so the
        // per-instance metaClass write here intercepts cleanly. The
        // captured hubGetRef is the @Shared HubInternalGetMock whose
        // internal maps get reset() between tests, so a single wire-up
        // in setupSpec routes all tests to a fresh-feeling stub.
        target.metaClass.hubInternalGet = { String p, Map pp = [:], Integer t = 30 ->
            hubGetRef.call(p, pp, t)
        }
        // An already-encoded path goes to the same stub, registered under its encoded form.
        target.metaClass.hubInternalGetEncoded = { String p, Integer t = 30 ->
            hubGetRef.call(p, [:])
        }
        if (stubBackupIndexStore()) {
            def storeRef = backupIndexStore
            target.metaClass._readItemBackupIndexStore = { ->
                if (storeRef.readError) throw storeRef.readError
                storeRef.json
            }
            target.metaClass._writeItemBackupIndexStore = { String json -> storeRef.json = json }
        }
        // A backup's export needs the hub's own export call; specs about it opt in by
        // overriding this.
        target.metaClass._rmNativeExportForBackup = { Integer appId -> [error: "not exported in the test harness"] }
        // The hub's button functions, answering what a live hub answered.
        target.metaClass.buttonLink = { String name, String text, String css, String state, String title, String size ->
            "<div class='form-group'><input type='hidden' name='${name}.type' value='button'></div><div><div class='submitOnChange app-button-link ${css}' title='' onclick='buttonClick(this); return false;' data-stateAttribute='${state}' style='cursor:pointer;font-size:${size}' title='${title}'>${text}</div></div><input type='hidden' name='settings[${name}]' value=''>".toString()
        }
        target.metaClass.buttonLinkWithConfirm = { String name, String text, String ask ->
            "<div class='form-group'><input type='hidden' name='${name}.type' value='button'></div><div><div class='submitOnChange app-button-link' title='' onclick='confirmAppAction(this); return false;' data-confirmation-message=\"${ask}\" style='color:var(--hubitat-link-color, #1A77C9);cursor:pointer;' title=''>${text}</div></div><input type='hidden' name='settings[${name}]' value=''>".toString()
        }
        target.metaClass.buttonLinkDisabled = { String text, String label, String title ->
            "<div><div class='p-disabled' title='${title}' aria-label='${label}' aria-disabled='true'>${text}</div></div>".toString()
        }
        // The page rules a live hub's main.js gives (the vendored copy is that file), without a read in every call list.
        // UiPageRulesSpec covers the read itself.
        if (target.metaClass.respondsTo(target, '_uiReadPageRules', String)) {
            if (uiPageRules == null) uiPageRules = target._uiReadPageRules(new File('resources/hub2-source/main.js').getText('UTF-8')) as Map
            def rules = uiPageRules
            target.metaClass._uiPageRules = { -> rules }
        }
        // Replace HubitatAppScript's private factory closures so the
        // script's own concrete addChildApp / getChildApps / getChildAppById
        // route to spec-controlled fixtures. See class javadoc for why
        // metaClass overrides don't work here. Wired once against the
        // shared script; the closures read from @Shared fields so each
        // test's fixture content is visible without re-wiring.
        def factoryField = HubitatAppScript.getDeclaredField('childAppFactory')
        factoryField.accessible = true
        factoryField.set(target, { String ns, String name, String label, Map props = [:] ->
            if (self.mockChildAppForCreate == null) {
                throw new IllegalStateException(
                    "Spec invoked addChildApp(${ns}, ${name}, ${label}) but " +
                    "mockChildAppForCreate was not assigned. Set " +
                    "`mockChildAppForCreate = new TestChildApp(...)` in given:.")
            }
            self.mockChildAppForCreate
        } as Closure)

        def accessorField = HubitatAppScript.getDeclaredField('childAppAccessor')
        accessorField.accessible = true
        accessorField.set(target, { String op, Object arg = null ->
            switch (op) {
                case 'list':
                    return childAppsRef
                case 'get':
                    return childAppsRef.find { it.id?.toString() == arg?.toString() }
                case 'getByLabel':
                    return childAppsRef.find { it.label == arg }
                case 'delete':
                    childAppsRef.removeAll { it.id?.toString() == arg?.toString() }
                    return null
                default:
                    // Loud failure beats silent null-return if a future
                    // eighty20results release adds a new `op` verb.
                    throw new IllegalStateException(
                        "Unknown childAppAccessor op: '${op}' — the harness " +
                        "mock needs a new case; see src/test/groovy/support/HarnessSpec.groovy")
            }
        } as Closure)
    }

    private void wireRequestProxy(Object target) {
        def injectedField = me.biocomp.hubitat_ci.app.HubitatAppScript
            .getDeclaredField('injectedMappingHandlerData')
        injectedField.accessible = true
        Map injectedMap = injectedField.get(target) as Map
        if (injectedMap == null) {
            injectedMap = [:]
            injectedField.set(target, injectedMap)
        }
        injectedMap['request'] = mcpDriver.scriptRequest
    }
}
