// Executed by parse_check.groovy --self-test under the same Groovy 2.4 runtime as the gate.
import org.codehaus.groovy.ast.ClassHelper

def cases = [
    ['single-line', 'def f = { -> 1 }', ['1:9']],
    ['compact', 'def f = {->1}', ['1:9']],
    ['argument', 'run({  ->  x() })', ['1:5']],
    ['split-header', 'def f = {\n -> 1 }', ['1:9']],
    ['comment-header', 'def f = { /* explanation */ -> 1 }', ['1:9']],
    ['quoted-literal', "def s = 'literal { -> }'", []],
    ['block-comment', '/* example { -> } */', []],
    ['line-comment', '// example { -> }', []],
    ['url-before-closure', "def url = 'https://x'; def f = { -> 1 }", ['1:32']],
    ['triple-single', "def s = '''literal\n{ -> }'''", []],
    ['triple-double', 'def s = """literal\n{ -> }"""', []],
    ['slashy', 'def s = /literal { -> }/', []],
    ['dollar-slashy', 'def s = $/literal { -> }/$', []],
    ['gstring', 'def s = "value ${ { -> 1 }() }"', ['1:19']],
    ['gstring-lazy', 'def s = "value ${ -> 1 }"', ['1:17']],
    ['gstring-triple', 'def s = """value ${ { -> 1 }() }"""', ['1:21']],
    ['gstring-slashy', 'def s = /value ${ { -> 1 }() }/', ['1:19']],
    ['gstring-dollar-slashy', 'def s = $/value ${ { -> 1 }() }/$', ['1:20']],
    ['nested', 'def f = { x ->\n    { -> { -> x } }\n}', ['2:5', '2:10']],
    ['implicit-it', 'def f = { it }; def g = { 1 }; def h = { return { it } }', []],
    ['explicit', 'def f = { a, b -> a + b }; def g = { String x -> x }', []],
    ['defaulted', 'def f = { x = 1 -> x }; def g = { String x = "ok" -> x }', []],
    ['field-initializer', 'class Sample {\n    def f = { -> 1 }\n}', ['2:13']],
    ['static-initializer', 'class Sample {\n    static { def f = { -> 1 } }\n}', ['2:22']],
    ['object-initializer', 'class Sample {\n    { def f = { -> 1 } }\n}', ['2:15']],
    ['constructor', 'class Sample {\n    Sample() { def f = { -> 1 } }\n}', ['2:24']],
    ['method', 'class Sample {\n    def run() { return { -> 1 } }\n}', ['2:24']],
    ['inner-class', 'class Sample {\n    static class Inner { def f = { -> 1 } }\n}', ['2:34']],
    ['anonymous-class', 'def x = new Object() {\n    def f = { -> 1 }\n}', ['2:13']],
    ['default-expression', 'def work(f = { -> 1 }) {}', ['1:14']],
    ['closure-default-expression', 'def f = { x = { -> 1 } -> x }', ['1:15']],
    ['unresolved-type', 'MissingHubType x\ndef f = { -> 1 }', ['2:9']],
]
// Sandbox allowlist cases: [name, source, [[line, reported class], ...]].
def sandboxCases = [
    ['sandbox-allowed', '''import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
@Field static final Map CACHE = new ConcurrentHashMap()
class Local {
    static class Inner {}
}
interface Marker {}
class Sub extends Local implements Marker {}
class Ordered extends java.util.LinkedHashMap {}
def work(BigDecimal n, int[] counts, byte[][] raw) {
    def m = new java.util.LinkedHashMap()
    if (n instanceof java.math.BigDecimal) m.a = 1
    Map.Entry entry = null
    def builder = new java.util.Locale.Builder()
    Local.Inner inner = new Local.Inner()
    def f = { String s -> s }
    for (Integer i in [1]) {}
    try {
        Integer.parseInt('x')
    } catch (NumberFormatException e) {
        throw new IllegalStateException('bad number', e)
    }
}''', []],
    ['sandbox-file', "def f = new java.io.File('x')", [[1, 'java.io.File']]],
    ['sandbox-deque', 'def q = new ArrayDeque()', [[1, 'java.util.ArrayDeque']]],
    ['sandbox-thread', 'Thread.sleep(1)', [[1, 'java.lang.Thread']]],
    ['sandbox-instanceof', 'def ok(x) { x instanceof java.io.InputStream }', [[1, 'java.io.InputStream']]],
    ['sandbox-iterator-local', 'java.util.Iterator i = [1].iterator()', [[1, 'java.util.Iterator']]],
    ['sandbox-iterator-signature', 'java.util.Iterator walk(\n        java.util.Iterator i) { i }', [[1, 'java.util.Iterator'], [2, 'java.util.Iterator']]],
    ['sandbox-cast', 'def s = [] as java.util.Stack', [[1, 'java.util.Stack']]],
    ['sandbox-field', 'class Holder {\n    private java.util.Stack items\n}', [[2, 'java.util.Stack']]],
    ['sandbox-class-header', 'class Blocked extends java.util.ArrayDeque\n        implements java.io.Serializable {}',
        [[1, 'java.util.ArrayDeque'], [2, 'java.io.Serializable']]],
    ['sandbox-object-initializer', "class Holder {\n    { def f = new java.io.File('x') }\n}", [[2, 'java.io.File']]],
    ['sandbox-closure-param', 'def f = { java.util.Stack s -> s }', [[1, 'java.util.Stack']]],
    ['sandbox-for-variable', 'for (java.util.Stack s in []) {}', [[1, 'java.util.Stack']]],
    ['sandbox-array', 'java.io.File[] files = null', [[1, 'java.io.File']]],
    ['sandbox-annotation', '@groovy.transform.Memoized\ndef f() { 1 }', [[1, 'groovy.transform.Memoized']]],
    ['sandbox-hub-unlisted', 'import com.hubitat.hub.domain.InstalledApp\ndef x() { 1 }', [[1, 'com.hubitat.hub.domain.InstalledApp']]],
    // A typed hub class does not stop the walk: the blocked class after it is still found.
    ['sandbox-hub-typed', 'import com.hubitat.app.DeviceWrapper\ndef x(DeviceWrapper d) { new java.util.Stack() }', [[2, 'java.util.Stack']]],
    ['sandbox-star-import-use', "import java.io.*\ndef f = new File('x')", [[2, 'java.io.File']]],
    // A hub star import is tried before the default imports: a JDK name must still resolve to the JDK class.
    ['sandbox-hub-star-jdk', "import hubitat.helper.*\ndef f = new File('x')", [[2, 'java.io.File']]],
    ['sandbox-hub-star-ok', "import com.hubitat.app.*\nMap m = [:]\ndef x = m", []],
    ['sandbox-imports', 'import java.util.concurrent.locks.ReentrantLock\nimport java.lang.reflect.*\nimport static java.lang.System.currentTimeMillis\ndef x = 1',
        [[1, 'java.util.concurrent.locks.ReentrantLock'], [2, 'java.lang.reflect.*'], [3, 'java.lang.System']]],
]

File scratch = File.createTempDir('parse24-fixtures-', '')
int failures = 0
// blocked: [[location prefix, class], ...] expected as "blocked class reference" lines.
def verify = { String name, File file, List expected, String error = null, List blocked = [] ->
    def bytes = new ByteArrayOutputStream()
    def stream = new PrintStream(bytes, true, 'UTF-8')
    def stdout = System.out
    def stderr = System.err
    int rc
    try {
        System.setOut(stream)
        System.setErr(stream)
        rc = checkFile(file.absolutePath)
    } finally {
        System.setOut(stdout)
        System.setErr(stderr)
        stream.close()
    }
    String output = bytes.toString('UTF-8')
    int count = output.readLines().count { it.contains(': closure parameters are null;') }
    def blockedLines = output.readLines()*.trim().findAll { it.contains(': blocked class reference ') }
    boolean ok = rc == ((expected || error || blocked) ? 1 : 0) && count == expected.size() && blockedLines.size() == blocked.size()
    expected.each { ok &= output.contains(it + ': closure parameters are null;') }
    blocked.each { prefix, cls -> ok &= blockedLines.any { it.startsWith(prefix) && it.endsWith(': blocked class reference ' + cls) } }
    if (error) ok &= output.contains(error)
    ok &= !output.readLines().any { it.startsWith('NOTE') }
    if (rc == 0) ok &= output.contains('sandbox allowlist check')
    ok &= !output.contains('CLASS_GENERATION') && !output.contains('sandbox check SKIPPED')
    if (!ok) {
        failures++
        println "SELF-TEST FAIL ${name}: rc=${rc}, expected locations=${expected}, error=${error}, blocked=${blocked}\n${output}"
    } else {
        println "SELF-TEST PASS ${name}"
        output.readLines().findAll { it.startsWith('FAIL') || it.startsWith('MISSING:') || it.contains(': closure parameters are null;') || it.contains(': blocked class reference ') }.each { println "  ${it}" }
    }
}
try {
    cases.each { name, source, locations ->
        File f = new File(scratch, name + '.groovy')
        f.setText(source, 'UTF-8')
        verify(name, f, locations.collect { f.absolutePath + ':' + it })
    }
    sandboxCases.each { name, source, refs ->
        File f = new File(scratch, name + '.groovy')
        f.setText(source, 'UTF-8')
        verify(name, f, [], null, refs.collect { line, cls -> [f.absolutePath + ':' + line + ':', cls] })
    }
    // Stock Groovy cannot resolve hub classes, so the hub-namespace rule is checked directly.
    [['hubitat.helper.RMUtils', true], ['com.hubitat.hub.domain.Attribute', true], ['com.hubitat.app.FixtureOnly', false],
     ['hubitatx.Helper', false]].each { cls, want ->
        boolean ok = isAllowed(ClassHelper.make(cls), [] as Set) == want
        if (!ok) failures++
        println "SELF-TEST ${ok ? 'PASS' : 'FAIL'} hub-namespace ${cls}"
    }
    File unresolved = new File(scratch, 'unresolved.groovy')
    unresolved.setText('def x(DeviceWrapper d) { d }', 'UTF-8')
    verify('unresolved-class', unresolved, [], 'unable to resolve class DeviceWrapper')
    File missing = new File(scratch, 'missing.groovy')
    verify('missing-input', missing, [], 'MISSING: ' + missing.absolutePath)
    verify('directory-input', scratch, [], 'MISSING: ' + scratch.absolutePath)

    File libDir = new File(scratch, 'libraries')
    libDir.mkdir()
    File lib = new File(libDir, 'origin.groovy')
    lib.setText('library(\r\n    name: "Origin", namespace: "test"\r\n)\r\n\r\ndef helper() {\r\n    return { -> 1 }\r\n}\r\n', 'UTF-8')
    File app = new File(scratch, 'app.groovy')
    app.setText('// app\r\n#include test.Origin\r\n#include test.Origin\r\ndef f = { -> 2 }\r\n', 'UTF-8')
    verify('library-and-app-origins', app, [lib.absolutePath + ':6:12', app.absolutePath + ':4:9'])
    def mapped = resolverClass.resolveWithOrigins(app.getText('UTF-8'), libDir, app)
    String expectedResolved = '// app\n// --- inlined library test.Origin (CI/test parity with the hub paste) ---\ndef helper() {\r\n    return { -> 1 }\r\n}\ndef f = { -> 2 }\n'
    assert mapped.source == expectedResolved
    assert resolverClass.resolve(app.getText('UTF-8'), libDir) == expectedResolved
    lib.setText('library(name: "Origin", namespace: "test"); def f = { -> 1 }', 'UTF-8')
    app.setText('#include test.Origin\n', 'UTF-8')
    verify('same-line-library-origin', app, [lib.absolutePath + ':1:53'])
    app.setText('#include test.Absent\n', 'UTF-8')
    verify('missing-library', app, [], 'has no matching library')

    lib.setText('library(name: "Origin", namespace: "test")\ndef helper() { new ArrayDeque() }\n', 'UTF-8')
    app.setText('#include test.Origin\n', 'UTF-8')
    verify('blocked-library-origin', app, [], null, [[lib.absolutePath + ':2:16:', 'java.util.ArrayDeque']])

    // Runs work with stdout and stderr captured; returns [rc, output].
    def capture = { Closure work ->
        def bytes = new ByteArrayOutputStream()
        def stream = new PrintStream(bytes, true, 'UTF-8')
        def stdout = System.out
        def stderr = System.err
        int rc
        try { System.setOut(stream); System.setErr(stream); rc = work() as int }
        finally { System.setOut(stdout); System.setErr(stderr); stream.close() }
        [rc, bytes.toString('UTF-8')]
    }
    def report = { String name, boolean ok, String detail ->
        if (!ok) failures++
        println "SELF-TEST ${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ": ${detail}"}"
    }

    setBaseRef('main')
    // Class-size ratchet: measure a tiny class, then check it against baselines and base-branch sizes
    // above, at and below it.
    File sized = new File(scratch, 'ratchet-sample.groovy')
    sized.setText('def work(m) { m.a(); m.b(); m.c() }', 'UTF-8')
    def (sizeRc, sizeOut) = capture { checkFile(sized.absolutePath) }
    def measured = sizeOut =~ /ratchet-sample uses (\d+) constant-pool entries/
    if (!measured.find()) throw new IllegalStateException("SELF-TEST FAIL ratchet-measure: the sample was not measured:\n${sizeOut}")
    int sampleCp = measured.group(1) as int
    String grew = "FAIL (class grew past its baseline): ${sized.absolutePath}: ratchet-sample uses ${sampleCp} constant-pool entries"
    try {
        setBaseline(['ratchet-sample': sampleCp - 1])
        verify('ratchet-grew', sized, [], "${grew}, 1 more than its baseline ${sampleCp - 1}")
        setBaseline(['ratchet-sample': sampleCp])
        verify('ratchet-equal', sized, [])
        // A shrink passes with no note: the post-merge job lowers the entry.
        setBaseline(['ratchet-sample': sampleCp + 5])
        verify('ratchet-shrank', sized, [])
        setBaseline(['some-other-class': 1])
        verify('ratchet-unlisted', sized, [])
        // The limit is the lower of the entry and the base branch's measured size.
        setBaseline(['ratchet-sample': sampleCp + 5])
        setBaseCounts(['ratchet-sample': sampleCp - 2])
        verify('ratchet-base-smaller', sized, [], "FAIL (class grew past main's size): ${sized.absolutePath}: ratchet-sample uses ${sampleCp} " +
            "constant-pool entries, 2 more than main measures (${sampleCp - 2}); its entry ${sampleCp + 5} is lowered to that after the merge.")
        setBaseCounts(['ratchet-sample': sampleCp + 3])
        verify('ratchet-base-larger', sized, [])
        setBaseline(['ratchet-sample': sampleCp - 1])
        verify('ratchet-base-over-entry', sized, [], "${grew}, 1 more than its baseline ${sampleCp - 1}")
    } finally {
        setBaseCounts([:])
        setBaseline(readBaseline(new File(repoRoot, 'ci/groovy24-parse/class-size-baseline.json').getText('UTF-8')))
    }

    // measureBase: the same path in the base tree is measured with this checker; dist/ builds, files new
    // in this change and files without an entry are skipped; a base file that cannot compile fails.
    File baseTree = new File(scratch, 'base-tree')
    File baseSample = new File(baseTree, 'ratchet-sample.groovy')
    new File(baseTree, 'dist').mkdirs()
    baseSample.setText('def work(m) { m.a(); m.b(); m.c(); m.d() }', 'UTF-8')
    new File(baseTree, 'dist/ratchet-sample.groovy').setText('def x = 1', 'UTF-8')
    File headDist = new File(scratch, 'dist/ratchet-sample.groovy')
    headDist.parentFile.mkdirs()
    headDist.setText('def x = 1', 'UTF-8')
    File absentInBase = new File(scratch, 'ratchet-new.groovy')
    absentInBase.setText('def x = 1', 'UTF-8')
    try {
        setBaseline(['ratchet-sample': 999999, 'ratchet-new': 999999])
        def counts = [:]
        setBaseCounts(counts)
        def (mRc, mOut) = capture { measureBase(sized.absolutePath, scratch, baseTree) }
        def baseMeasured = mOut =~ /BASE SIZE main ratchet-sample\.groovy: ratchet-sample uses (\d+) constant-pool entries/
        report('base-measured', mRc == 0 && baseMeasured.find() && counts['ratchet-sample'] == (baseMeasured.group(1) as int) &&
            counts['ratchet-sample'] > sampleCp, "rc=${mRc}, counts=${counts}\n${mOut}")
        counts.clear()
        def (dRc, dOut) = capture { measureBase(headDist.absolutePath, scratch, baseTree) + measureBase(absentInBase.absolutePath, scratch, baseTree) }
        report('base-skipped', dRc == 0 && !counts && !dOut.trim(), "rc=${dRc}, counts=${counts}\n${dOut}")
        baseSample.setText('def f = (x) -> x', 'UTF-8')
        def (bRc, bOut) = capture { measureBase(sized.absolutePath, scratch, baseTree) }
        report('base-unmeasurable', bRc == 1 && bOut.contains('FAIL (class size on main not measured): ratchet-sample.groovy: ') &&
            bOut.contains('so main itself must be fixed first') && !counts, "rc=${bRc}\n${bOut}")
    } finally {
        setBaseCounts([:])
        setBaseline(readBaseline(new File(repoRoot, 'ci/groovy24-parse/class-size-baseline.json').getText('UTF-8')))
    }

    // A file that fails an earlier gate still counts as checked, so its entry is not reported as unmatched.
    File earlyFail = new File(scratch, 'early-fail.groovy')
    earlyFail.setText('def f = (x) -> x', 'UTF-8')
    verify('early-fail-parse', earlyFail, [], 'FAIL (Groovy 2.4.21 parse)')
    def (efRc, efOut) = capture { checkBaselines(['early-fail': 5], checkedClasses(), null, 'main', null, true) }
    report('early-fail-entry-matched', efRc == 0 && !efOut.contains('matched no checked file') &&
        efOut.contains('OK   (class-size baseline): 1 of 1 entries matched a checked file'), "rc=${efRc}\n${efOut}")

    // The base-branch guard: lowering and adding pass; raising or removing an entry fails.
    [['ratchet-base-lowered', [a: 9, b: 5], [a: 10, b: 5], []],
     ['ratchet-base-added', [a: 10, c: 3], [a: 10], []],
     ['ratchet-base-raised', [a: 11], [a: 10], ['a was raised from 10 to 11']],
     ['ratchet-base-removed', [:], [a: 10], ['a was removed (base branch lists it at 10)']]].each { name, head, base, want ->
        def got = baselineRaises(head, base)*.toString()
        report(name, got == want, "got ${got}")
    }
    // The checks after every file is checked. Every case lists the text it must print; a NOTE or
    // FAIL it does not list fails the case.
    File baseRootDir = new File(scratch, 'base-root')
    File baseJson = new File(baseRootDir, 'ci/groovy24-parse/class-size-baseline.json')
    baseJson.parentFile.mkdirs()
    String root = baseRootDir.absolutePath
    String noFile = new File(scratch, 'base-root-empty').with { mkdirs(); absolutePath }
    String unmatchedFail = 'FAIL (class-size baseline entry matched no checked file): typo'
    String baseOk = 'OK   (class-size baseline vs main): no entry raised or removed'
    String skipped = 'NOTE class-size baseline: no base branch given (CLASS_CP_BASE_ROOT), so the base comparison was skipped'
    String raised = 'FAIL (class-size baseline raised): ci/groovy24-parse/class-size-baseline.json'
    String noBaseRoot = 'FAIL (class-size baseline vs base branch): CLASS_CP_BASE_ROOT is '
    def baselineCases = [
        // name, head, checked, baseRoot, event, allFiles, base file text, rc, texts
        ['baselines-matched', [a: 10], ['a'], null, null, true, null, 0, ['OK   (class-size baseline): 1 of 1 entries matched a checked file', skipped]],
        ['baselines-unmatched', [a: 10, typo: 5], ['a'], null, null, true, null, 1, [unmatchedFail, skipped]],
        ['baselines-unmatched-some-files', [a: 10, typo: 5], ['a'], null, null, false, null, 0, [skipped]],
        ['baselines-base-same', [a: 10], ['a'], root, 'pull_request', true, '{"a": 10}', 0, ['1 of 1 entries matched', baseOk]],
        ['baselines-base-raised', [a: 11], ['a'], root, 'pull_request', true, '{"a": 10}', 1, [raised, 'a was raised from 10 to 11']],
        ['baselines-base-raised-some-files', [a: 11], [], root, 'pull_request', false, '{"a": 10}', 1, [raised, 'a was raised from 10 to 11']],
        ['baselines-base-missing', [a: 10], ['a'], noFile, 'pull_request', true, null, 0, ['NOTE class-size baseline: main has none']],
        ['baselines-base-string', [a: 10], ['a'], root, 'pull_request', true, '{"a": "10"}', 1,
            ["FAIL (main's class-size baseline unreadable): main:ci/groovy24-parse/class-size-baseline.json: entry a is \"10\" (a string); " +
             'write a positive whole number without quotes', 'Fix the file on main itself; this change cannot.']],
        ['baselines-base-empty', [a: 10], ['a'], root, 'pull_request', true, '', 1, ['class-size-baseline.json: the file is empty;']],
        ['baselines-base-truncated', [a: 10], ['a'], root, 'pull_request', true, '{"a": ', 1, ["FAIL (main's class-size baseline unreadable)"]],
        ['baselines-pr-no-base', [a: 10], ['a'], null, 'pull_request', true, null, 1, [noBaseRoot + 'unset']],
        ['baselines-pr-base-not-dir', [a: 10], ['a'], new File(scratch, 'absent').absolutePath, 'pull_request', true, null, 1, [noBaseRoot + 'not a directory']],
        ['baselines-dispatch-no-base', [a: 10], ['a'], null, 'workflow_dispatch', true, null, 0, [skipped]],
    ]
    baselineCases.each { name, head, seen, baseRoot, event, allFiles, baseText, wantRc, wantTexts ->
        if (baseText != null) baseJson.setText(baseText, 'UTF-8')
        def (rc, out) = capture { checkBaselines(head, seen as Set, baseRoot, 'main', event, allFiles) }
        def flagged = out.readLines().findAll { it.startsWith('NOTE') || it.startsWith('FAIL') }
        boolean ok = rc == wantRc && wantTexts.every { out.contains(it) } && flagged.every { line -> wantTexts.any { line.contains(it) } }
        report(name, ok, "rc=${rc}\n${out}")
    }

    // A baseline that is empty, not an object, or has an entry that is not a positive whole number, is refused.
    [['{"a": "61252"}', 'entry a is "61252" (a string); write a positive whole number without quotes'],
     ['{"a": 1.5}', 'entry a is 1.5; write a positive whole number without quotes'],
     ['{"a": 0}', 'entry a is 0; write a positive whole number without quotes'],
     ['[1]', 'the baseline is not a JSON object'],
     [' \n', 'the file is empty']].each { text, want ->
        String got = null
        try { readBaseline(text) } catch (IllegalArgumentException e) { got = e.message }
        report("ratchet-bad-baseline ${text.trim()}", got?.contains(want), "message ${got}")
    }

    // Lowering after a merge: an entry drops to the largest measured count, never rises, and keys the
    // run did not measure stay; the file keeps its layout.
    report('lower-baseline', lowerBaseline([a: 10, b: 5, c: 7], [a: 8, b: 9]) == [a: 8, b: 5, c: 7], 'wrong entries')
    String realText = new File(repoRoot, 'ci/groovy24-parse/class-size-baseline.json').getText('UTF-8')
    report('lower-baseline-format', formatBaseline(readBaseline(realText)) == realText &&
        formatBaseline([a: 1, b: 2]) == '{\n  "a": 1,\n  "b": 2\n}\n', "formatted ${formatBaseline(readBaseline(realText))}")

    // Argument parsing, so a broken --all (which turns the unmatched-entry check off) fails here.
    [[['--all', 'a.groovy', 'b.groovy'], [allFiles: true, lower: false, selfTest: false, inputs: ['a.groovy', 'b.groovy']]],
     [['a.groovy'], [allFiles: false, lower: false, selfTest: false, inputs: ['a.groovy']]],
     [['--all', '--lower-baseline', 'a.groovy'], [allFiles: true, lower: true, selfTest: false, inputs: ['a.groovy']]],
     [['--self-test', '/root'], [allFiles: false, lower: false, selfTest: true, inputs: ['/root']]],
     [['--lower-baseline', 'a.groovy'], null],
     [['a.groovy', '--all'], null],
     [['--all', '--self-test', '/root'], null],
     [['--self-test'], null],
     [['--all'], null],
     [[], null]].each { argv, want ->
        def got = parseArgs(argv)
        report("parse-args ${argv}", got == want, "got ${got}")
    }
} finally {
    assert scratch.canonicalFile.parentFile == new File(System.getProperty('java.io.tmpdir')).canonicalFile
    assert scratch.name.startsWith('parse24-fixtures-')
    scratch.deleteDir()
}
println "Groovy 2.4 parse-check fixtures: ${failures == 0 ? 'PASS' : 'FAIL'}"
return failures ? 1 : 0
