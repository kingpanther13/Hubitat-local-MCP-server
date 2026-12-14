// Groovy 2.4 parse + sandbox allowlist check (issues #105, #209). Runs UNDER Groovy 2.4.21 (the version
// Hubitat's hub runtime uses, resolved by the isolated ci/groovy24-parse Gradle build) against each
// given .groovy file, AFTER resolving its `#include` library bodies (so it sees exactly what the hub
// compiles -- the inlined source, not the raw `#include` directive).
//
// Gates for Groovy 2.4 syntax, closure parameters, sandbox-allowed classes, and class size.
//
//  1. GROOVY 2.4 PARSE -- 3.0-only syntax/operators (e.g. null-safe indexing `?[`) that load fine on
//     the Groovy 3.0 Spock harness but fail to load on the 2.4 hub runtime.
//
//  2. SANDBOX ALLOWLIST -- the Hubitat sandbox rejects references to classes outside its allowlist
//     at parse time ("Expression [ClassExpression] is not allowed: java.io.InputStream"), which
//     neither the sandbox-off Spock harness nor a plain compile enforces. We compile to
//     CANONICALIZATION (every class reference resolved to its FQN), walk the AST and fail on any
//     class not in allowed-classes.txt, Hubitat's published list
//     (https://docs2.hubitat.com/en/developer/allowed-imports). Also allowed by rule, as the hub
//     does: primitives, Throwable subclasses, the script's own classes and the hubitat.* namespace;
//     a com.hubitat.* class only when listed.
//
//  3. CLASS SIZE -- compiles to bytecode and fails a class over CLASS_CP_BUDGET, a method over
//     METHOD_CODE_BUDGET, or a class over its entry in class-size-baseline.json. On a pull request
//     a class may also not grow past the base branch's measured size, and no entry may be raised or
//     removed. After a merge, --lower-baseline lowers each entry to main's size.
//
// Hub classes are not on this classpath, so hubitat.* / com.hubitat.* names resolve to stand-ins and
// the allowlist decides. Any other class CANONICALIZATION cannot resolve fails the file, as it does
// on the hub.

import org.codehaus.groovy.control.ClassNodeResolver
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement

class HubNamespaceResolver extends ClassNodeResolver {
    @Override
    ClassNodeResolver.LookupResult resolveName(String name, CompilationUnit unit) {
        def found = super.resolveName(name, unit)
        String simple = name.substring(name.lastIndexOf('.') + 1)
        // Only class-shaped names: a lowercase segment is a package the resolver probes on the way.
        if (found == null && (name.startsWith('hubitat.') || name.startsWith('com.hubitat.')) && simple && Character.isUpperCase(simple.charAt(0))) {
            // Any hub-namespace name whose simple name is one of Groovy's default imports (java.lang,
            // java.util, java.io, java.net, groovy.lang, groovy.util, BigDecimal, BigInteger) is left
            // to that class: a star import of a hub package is tried before the default imports, so
            // synthesizing it here would hide the JDK or Groovy class (java.io.File, Map).
            boolean defaultImport = simple in ['BigDecimal', 'BigInteger'] || ['java.lang.', 'java.util.', 'java.io.', 'java.net.', 'groovy.lang.', 'groovy.util.'].any { pkg ->
                // A LinkageError means the class exists but could not link: still a default import.
                try { Class.forName(pkg + simple, false, HubNamespaceResolver.classLoader); return true } catch (ClassNotFoundException ignored) { return false } catch (LinkageError ignored) { return true }
            }
            if (!defaultImport) found = new ClassNodeResolver.LookupResult(null, new ClassNode(name, 1, ClassHelper.OBJECT_TYPE))
        }
        return found
    }
}

// Constant-pool budget for one compiled app class, and bytecode budget for one method (the JVM
// caps both at 65535); see Gate 3 in checkFile.
CLASS_CP_BUDGET = 64000
METHOD_CODE_BUDGET = 60000

// --all: the complete parse24 file set. --lower-baseline needs it. Null means a usage error.
def parseArgs(List args) {
    boolean allFiles = args && args[0] == '--all'
    List rest = args.drop(allFiles ? 1 : 0)
    boolean lower = allFiles && rest && rest[0] == '--lower-baseline'
    List inputs = rest.drop(lower ? 1 : 0)
    if (!inputs || inputs.any { it in ['--all', '--lower-baseline'] }) return null
    boolean selfTest = inputs[0] == '--self-test'
    if (selfTest && (allFiles || inputs.size() != 2)) return null
    return [allFiles: allFiles, lower: lower, selfTest: selfTest, inputs: selfTest ? inputs.drop(1) : inputs]
}
def opts = parseArgs(args as List)
if (opts == null) {
    System.err.println "usage: parse_check.groovy [--all [--lower-baseline]] <file.groovy> [...] | --self-test <repo-root>"
    System.exit(2)
}
boolean allFiles = opts.allFiles
boolean selfTest = opts.selfTest
List<String> inputs = opts.inputs

// Inputs can be deployed fixtures below the root, including a missing expected file.
File repoRoot = new File(inputs[0]).absoluteFile
while (repoRoot != null && !new File(repoRoot, 'src/test/groovy/support/IncludeResolver.groovy').isFile()) {
    repoRoot = repoRoot.parentFile
}
if (repoRoot == null) {
    System.err.println "MISSING include-resolver above input: ${inputs[-1]}"
    System.exit(1)
}
File resolverFile = new File(repoRoot, 'src/test/groovy/support/IncludeResolver.groovy')
if (!resolverFile.exists()) {
    System.err.println "MISSING include-resolver: ${resolverFile}"
    System.exit(1)
}
def resolverClass = new GroovyClassLoader().parseClass(resolverFile)

File allowFile = new File(repoRoot, 'ci/groovy24-parse/allowed-classes.txt')
if (!allowFile.isFile()) {
    System.err.println "MISSING sandbox allowlist: ${allowFile}"
    System.exit(1)
}
// Class-size ratchet (gate 3). Keys are class names, i.e. file base names: the source and its dist/
// build share one entry.
File baselineFile = new File(repoRoot, 'ci/groovy24-parse/class-size-baseline.json')
if (!baselineFile.isFile()) {
    System.err.println "MISSING class-size baseline: ${baselineFile}"
    System.exit(1)
}
try {
    CLASS_CP_BASELINE = readBaseline(baselineFile.getText('UTF-8'))
} catch (Exception e) {
    System.err.println "FAIL (class-size baseline unreadable): ${baselineFile}: ${e.message}"
    System.exit(1)
}
CHECKED_CLASSES = [] as Set
// Class name to count: on the base branch, and the largest here.
BASE_COUNTS = [:]
MAX_COUNTS = [:]
BASE_REF = System.getenv('CLASS_CP_BASE_REF') ?: 'the base branch'

// The doc spells nested classes both as Map$Entry and HashMap.Entry; compare with dots.
def ALLOWED = allowFile.readLines('UTF-8')*.trim().findAll { it && !it.startsWith('#') }.collect { it.replace('$', '.') } as Set
def ALLOWED_PACKAGES = ALLOWED.collect { it.substring(0, it.lastIndexOf('.')) } as Set
def PRIMITIVES = ['boolean', 'byte', 'char', 'short', 'int', 'long', 'float', 'double', 'void'] as Set
// The hub allows the whole hubitat.* namespace; a com.hubitat.* class only by name.
def HUB_PREFIXES = ['hubitat.']
ClassNode THROWABLE = ClassHelper.make(Throwable)

def elementType = { ClassNode type ->
    while (type.isArray()) type = type.componentType
    return type
}
// local: dotted names of the classes the compiled source declares.
def isAllowed = { ClassNode type, Set local ->
    type = elementType(type)
    String fqn = type.name.replace('$', '.')
    return PRIMITIVES.contains(fqn) || local.contains(fqn) || ALLOWED.contains(fqn) ||
        HUB_PREFIXES.any { fqn.startsWith(it) } || type.isDerivedFrom(THROWABLE)
}
def isAllowedPackage = { String pkg ->
    ALLOWED_PACKAGES.contains(pkg) || HUB_PREFIXES.any { (pkg + '.').startsWith(it) }
}

// Stock Groovy processes null closure parameters successfully. The hub-specific transform is
// not exercised here. An isolated hub probe rejects { -> 42 } with HTTP 500 while the same
// app with { 42 } compiles; this guard excludes the shape without claiming the private mechanism.
def collectNullParameters = { CompilationUnit cu, Map resolved ->
    def findings = []
    def seen = Collections.newSetFromMap(new IdentityHashMap())
    for (Iterator it = cu.iterator(); it.hasNext();) {
        SourceUnit su = it.next()
        def visitor = new ClassCodeVisitorSupport() {
            protected SourceUnit getSourceUnit() { su }
            protected void visitConstructorOrMethod(MethodNode node, boolean constructor) {
                node.parameters?.each { it.initialExpression?.visit(this) }
                super.visitConstructorOrMethod(node, constructor)
            }
            void visitClosureExpression(ClosureExpression e) {
                if (e.parameters == null && seen.add(e)) {
                    findings << "${resolverClass.sourceLocation(resolved, e.lineNumber, e.columnNumber)}: closure parameters are null; use a named method or explicit parameters"
                }
                e.parameters?.each { it.initialExpression?.visit(this) }
                super.visitClosureExpression(e)
            }
        }
        su.AST.classes.each { visitor.visitClass(it) }
    }
    return findings
}

// Compile to CANONICALIZATION and collect references to classes outside the sandbox allowlist; an
// unresolvable class throws to the caller. Nodes without a source position are compiler-generated.
def collectBlocked = { CompilationUnit cu, Map resolved ->
    cu.setClassNodeResolver(new HubNamespaceResolver())
    cu.compile(Phases.CANONICALIZATION)
    def findings = new LinkedHashSet()
    def add = { ASTNode node, String name ->
        findings << "${resolverClass.sourceLocation(resolved, node.lineNumber, node.columnNumber)}: blocked class reference ${name}".toString()
    }
    Set local = []
    for (Iterator units = cu.iterator(); units.hasNext();) {
        units.next().AST?.classes?.each { cn -> local << cn.name.replace('$', '.') }
    }
    for (Iterator it = cu.iterator(); it.hasNext();) {
        SourceUnit su = it.next()
        def module = su.AST
        if (module == null) continue
        (module.imports + module.staticImports.values() + module.staticStarImports.values()).each { imp ->
            if (!isAllowed(imp.type, local)) add(imp, elementType(imp.type).name)
        }
        module.starImports.each { imp ->
            String pkg = imp.packageName.endsWith('.') ? imp.packageName[0..-2] : imp.packageName
            if (!isAllowedPackage(pkg)) add(imp, pkg + '.*')
        }
        def visitor = new ClassCodeVisitorSupport() {
            private final Set declared = Collections.newSetFromMap(new IdentityHashMap())
            protected SourceUnit getSourceUnit() { su }
            private void report(ClassNode type, ASTNode node) {
                if (type != null && node.lineNumber > 0 && !isAllowed(type, local)) add(node, elementType(type).name)
            }
            private void parameters(Parameter[] params) {
                for (Parameter p : params ?: []) {
                    report(p.type, p)
                    p.initialExpression?.visit(this)
                }
            }
            // visitClass skips the declared supertypes; compiler-supplied ones carry no position.
            void visitClass(ClassNode node) {
                for (ClassNode type : [node.unresolvedSuperClass] + (node.interfaces as List)) report(type, type)
                super.visitClass(node)
            }
            void visitAnnotations(AnnotatedNode node) {
                for (annotation in node.annotations) report(annotation.classNode, annotation)
                super.visitAnnotations(node)
            }
            protected void visitConstructorOrMethod(MethodNode node, boolean constructor) {
                if (!constructor) report(node.returnType, node)
                parameters(node.parameters)
                super.visitConstructorOrMethod(node, constructor)
            }
            void visitField(FieldNode node) { report(node.type, node); super.visitField(node) }
            void visitClassExpression(ClassExpression e) { report(e.type, e); super.visitClassExpression(e) }
            void visitCastExpression(CastExpression e) { report(e.type, e); super.visitCastExpression(e) }
            void visitConstructorCallExpression(ConstructorCallExpression e) { report(e.type, e); super.visitConstructorCallExpression(e) }
            void visitStaticMethodCallExpression(StaticMethodCallExpression e) { report(e.ownerType, e); super.visitStaticMethodCallExpression(e) }
            void visitClosureExpression(ClosureExpression e) { parameters(e.parameters); super.visitClosureExpression(e) }
            void visitCatchStatement(CatchStatement s) { report(s.variable.type, s); super.visitCatchStatement(s) }
            void visitForLoop(ForStatement s) { report(s.variableType, s); super.visitForLoop(s) }
            void visitDeclarationExpression(DeclarationExpression e) {
                def left = e.leftExpression
                for (v in (left instanceof TupleExpression ? left.expressions : [left])) {
                    if (v instanceof VariableExpression) {
                        declared << v
                        report(v.originType, e)
                    }
                }
                super.visitDeclarationExpression(e)
            }
            // Typed variables declared outside a DeclarationExpression; references are skipped.
            void visitVariableExpression(VariableExpression e) {
                if (!declared.contains(e) && !e.dynamicTyped && (e.accessedVariable == null || e.accessedVariable.is(e))) {
                    report(e.originType, e)
                }
                super.visitVariableExpression(e)
            }
        }
        module.classes.each { visitor.visitClass(it) }
    }
    return findings as List
}

def checkFile = { String path ->
    int rc = 0
    def f = new File(path)
    CHECKED_CLASSES << (f.name - ~/\.groovy$/)
    if (!f.isFile()) {
        System.err.println "MISSING: ${path}"
        return 1
    }
    Map mapped
    String resolved
    try {
        mapped = resolverClass.resolveWithOrigins(f.getText('UTF-8'), new File(f.absoluteFile.parentFile, 'libraries'), f)
        resolved = mapped.source
    } catch (Throwable e) {
        System.err.println "FAIL (#include resolve): ${path}"
        System.err.println e.message
        return 1
    }

    // Gate 1: Groovy 2.4 syntax (CONVERSION).
    def cu = new CompilationUnit(new CompilerConfiguration())
    cu.addSource(f.name, resolved)
    try {
        cu.compile(Phases.CONVERSION)
    } catch (Throwable e) {
        System.err.println "FAIL (Groovy ${GroovySystem.version} parse): ${path}"
        System.err.println e.message
        return 1
    }

    def closureFindings = collectNullParameters(cu, mapped)
    if (closureFindings) {
        System.err.println "FAIL (null closure parameters): ${path}"
        closureFindings.each { System.err.println "  ${it}" }
        return 1
    }

    // Gate 2: sandbox allowlist check (CANONICALIZATION + AST walk).
    def findings
    try {
        findings = collectBlocked(cu, mapped)
    } catch (Throwable e) {
        System.err.println "FAIL (Groovy ${GroovySystem.version} compile): ${path}"
        System.err.println e.message
        return 1
    }
    if (findings) {
        System.err.println "FAIL (Hubitat sandbox: blocked class reference): ${path}"
        findings.each { System.err.println "  ${it}" }
        System.err.println "  The hub rejects classes outside its sandbox allowlist at parse time (ci/groovy24-parse/allowed-classes.txt). Duck-type or use an allowed class."
        rc = 1
    } else {
        println "OK   (Groovy ${GroovySystem.version} parse + sandbox allowlist check): ${path}"
    }

    // Gate 3: class size. The JVM caps a class at 65535 constant-pool entries, and the hub
    // compiles the app with every #include inlined into one class: past the cap it refuses to
    // load the app at all ("Class too large"), which no parse-level check sees. The hub's own
    // compile adds entries on top of this count: 65,237 here loaded on a C-8, 65,439 did not.
    def size = classSize(f.name, resolved)
    if (size.tooLarge) {
        System.err.println "FAIL (class too large for the JVM): ${path}"
        System.err.println "  ${size.message}"
        rc = 1
    } else if (size.error) {
        System.err.println "FAIL (class size not measured: ${size.error}): ${path}"
        rc = 1
    } else {
        if (size.cp > CLASS_CP_BUDGET) {
            System.err.println "FAIL (class over budget): ${path}: ${size.name} uses ${size.cp} constant-pool entries, budget ${CLASS_CP_BUDGET}"
            System.err.println "  The hub refused to load the app at 65,439 here. Shrink the class before adding code."
            rc = 1
        }
        MAX_COUNTS[size.name] = Math.max(MAX_COUNTS[size.name] ?: 0, size.cp)
        def ratchet = ratchetFinding(size.name, size.cp, CLASS_CP_BASELINE, BASE_COUNTS[size.name], BASE_REF)
        if (ratchet) {
            System.err.println "FAIL (${ratchet.title}): ${path}: ${ratchet.text}"
            rc = 1
        }
        if (size.method.code > METHOD_CODE_BUDGET) {
            System.err.println "FAIL (method over budget): ${path}: ${size.method.name} is ${size.method.code} bytes of bytecode, budget ${METHOD_CODE_BUDGET}"
            System.err.println "  The JVM refuses a method over 65,535 bytes. Split it before adding code."
            rc = 1
        }
        println "CLASS SIZE ${path}: ${size.name} uses ${size.cp} constant-pool entries (budget ${CLASS_CP_BUDGET}); " +
            "largest method ${size.method.name} is ${size.method.code} bytes (budget ${METHOD_CODE_BUDGET}); " +
            "${size.classes} classes generated (closures included)"
    }

    return rc
}

// Measure path's counterpart in the base branch's tree into BASE_COUNTS. dist/ builds share their
// source's key, and a file new in this change or without an entry has nothing to compare.
def measureBase = { String path, File headRoot, File baseRoot ->
    String rel = headRoot.absoluteFile.toPath().relativize(new File(path).absoluteFile.toPath()).toString().replace('\\', '/')
    String name = new File(path).name - ~/\.groovy$/
    File base = new File(baseRoot, rel)
    if (rel.startsWith('dist/') || rel.startsWith('../') || !CLASS_CP_BASELINE.containsKey(name) || !base.isFile()) return 0
    def size
    try {
        def mapped = resolverClass.resolveWithOrigins(base.getText('UTF-8'), new File(base.parentFile, 'libraries'), base)
        size = classSize(base.name, mapped.source)
    } catch (Throwable e) {
        size = [error: (e.message ?: e.toString()).take(200)]
    }
    if (size.tooLarge || size.error) {
        System.err.println "FAIL (class size on ${BASE_REF} not measured): ${rel}: ${size.message ?: size.error}"
        System.err.println "  The ratchet compares with ${BASE_REF}'s size, so ${BASE_REF} itself must be fixed first."
        return 1
    }
    BASE_COUNTS[size.name] = size.cp
    println "BASE SIZE ${BASE_REF} ${rel}: ${size.name} uses ${size.cp} constant-pool entries"
    return 0
}

// Parse a baseline: a JSON object of class name to constant-pool count, every value a positive whole number.
def readBaseline(String text) {
    if (!text?.trim()) throw new IllegalArgumentException('the file is empty; write a JSON object of class name to count')
    def parsed = new groovy.json.JsonSlurper().parseText(text)
    if (!(parsed instanceof Map)) throw new IllegalArgumentException('the baseline is not a JSON object of class name to count')
    parsed.each { name, count ->
        if (!(count instanceof Integer) || count < 1) {
            String shown = count instanceof String ? "\"${count}\" (a string)" : "${count}"
            throw new IllegalArgumentException("entry ${name} is ${shown}; write a positive whole number without quotes")
        }
    }
    return parsed
}

// [title, text] when a listed class is over the lower of its entry and the base branch's size, else null.
def ratchetFinding(String className, int cp, Map baseline, Integer baseCp, String baseRef) {
    if (!baseline.containsKey(className)) return null
    int entry = baseline[className]
    String advice = "The class sits near the JVM's limit, so it may not grow: free at least that many in this change, " +
        "usually by running a call-heavy method body as a local closure (see executeTool; writes to @Field " +
        "variables must stay outside the closure), and leave ci/groovy24-parse/class-size-baseline.json as it is."
    if (baseCp != null && baseCp < entry && cp > baseCp) {
        return [title: "class grew past ${baseRef}'s size",
            text: "${className} uses ${cp} constant-pool entries, ${cp - baseCp} more than ${baseRef} measures (${baseCp}); " +
                "its entry ${entry} is lowered to that after the merge. ${advice}"]
    }
    if (cp > entry) {
        return [title: 'class grew past its baseline',
            text: "${className} uses ${cp} constant-pool entries, ${cp - entry} more than its baseline ${entry}. ${advice}"]
    }
    return null
}

// Every entry of the base branch's baseline must still be listed, at the same count or lower.
def baselineRaises(Map head, Map base) {
    base.collect { name, count ->
        if (!head.containsKey(name)) return "${name} was removed (base branch lists it at ${count})"
        if (head[name] > count) return "${name} was raised from ${count} to ${head[name]}"
        return null
    }.findAll()
}

// The checks that need every file checked first: on a full run, a baseline entry no file matched;
// with the base branch's tree at baseRoot, an entry raised or removed compared with its baseline.
// event is GITHUB_EVENT_NAME: a pull request without baseRoot fails. Returns rc.
def checkBaselines(Map head, Set checked, String baseRoot, String baseRef, String event, boolean allFiles) {
    int rc = 0
    def unmatched = allFiles ? (head.keySet() - checked).sort() : []
    if (unmatched) {
        System.err.println "FAIL (class-size baseline entry matched no checked file): ${unmatched.join(', ')}"
        System.err.println "  Each key must be the name of a checked class (its file's base name). Fix the key or remove the entry."
        rc = 1
    } else if (allFiles) {
        println "OK   (class-size baseline): ${head.keySet().intersect(checked).size()} of ${head.size()} entries matched a checked file"
    }
    if (!baseRoot || !new File(baseRoot).isDirectory()) {
        if (event == 'pull_request') {
            System.err.println "FAIL (class-size baseline vs base branch): CLASS_CP_BASE_ROOT is ${baseRoot ? "not a directory: ${baseRoot}" : 'unset'}"
            System.err.println "  The workflow step that checks out the base branch did not run or did not export it, so the ratchet cannot compare."
            return 1
        }
        println "NOTE class-size baseline: no base branch given (CLASS_CP_BASE_ROOT), so the base comparison was skipped"
        return rc
    }
    File baseFile = new File(baseRoot, 'ci/groovy24-parse/class-size-baseline.json')
    if (!baseFile.isFile()) {
        println "NOTE class-size baseline: ${baseRef} has none, so raised or removed entries are not checked"
        return rc
    }
    Map base
    try {
        base = readBaseline(baseFile.getText('UTF-8'))
    } catch (Exception e) {
        System.err.println "FAIL (${baseRef}'s class-size baseline unreadable): ${baseRef}:ci/groovy24-parse/class-size-baseline.json: ${e.message}"
        System.err.println "  Fix the file on ${baseRef} itself; this change cannot."
        return 1
    }
    def raises = baselineRaises(head, base)
    if (raises) {
        System.err.println "FAIL (class-size baseline raised): ci/groovy24-parse/class-size-baseline.json"
        raises.each { System.err.println "  ${it}" }
        System.err.println "  A change may lower an entry, never raise or remove one. Free the entries instead."
        return 1
    }
    println "OK   (class-size baseline vs ${baseRef}): no entry raised or removed"
    return rc
}

// Each entry lowered to its class's largest measured count; never raised, no key added or removed.
def lowerBaseline(Map baseline, Map measured) {
    baseline.collectEntries { name, entry -> [name, measured[name] != null ? Math.min(entry, measured[name] as int) : entry] }
}

// The baseline file's own layout: one entry per line, two-space indent.
def formatBaseline(Map baseline) {
    '{\n' + baseline.collect { name, count -> "  ${groovy.json.JsonOutput.toJson(name)}: ${count}" }.join(',\n') + '\n}\n'
}

// Generate bytecode, then report the largest class's constant-pool count and the largest method's
// bytecode length across every generated class (closures included).
def classSize(String name, String source) {
    def cu = new CompilationUnit(new CompilerConfiguration())
    cu.setClassNodeResolver(new HubNamespaceResolver())
    cu.addSource(name, source)
    try {
        cu.compile(Phases.CLASS_GENERATION)
    } catch (Throwable e) {
        def msg = (e.message ?: e.toString())
        return msg.contains('Class too large') ? [tooLarge: true, message: msg.take(300)] : [error: msg.take(200)]
    }
    def sizes = cu.classes.collect { gc -> classFileSizes(gc.name, gc.bytes) }
    if (!sizes) return [error: 'no classes generated']
    def out = sizes.max { it.cp }
    return [name: out.name, cp: out.cp, method: sizes*.method.max { it.code }, classes: sizes.size()]
}

// Walk a class file: the constant pool (count at bytes 8-9), then fields and methods, reading each
// method's Code attribute length.
def classFileSizes(String className, byte[] b) {
    def u2 = { int o -> ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff) }
    def u4 = { int o -> (((long) u2(o)) << 16) | u2(o + 2) }
    int cp = u2(8)
    def utf8 = [:]
    int p = 10
    for (int i = 1; i < cp; i++) {
        int tag = b[p] & 0xff
        if (tag == 1) { int len = u2(p + 1); utf8[i] = new String(b, p + 3, len, 'UTF-8'); p += 3 + len }
        else if (tag in [5, 6]) { p += 9; i++ }
        else if (tag in [3, 4, 9, 10, 11, 12, 17, 18]) p += 5
        else if (tag == 15) p += 4
        else p += 3   // 7, 8, 16, 19, 20
    }
    p += 6
    p += 2 + 2 * u2(p)
    def skipMembers = { boolean methods ->
        def best = [name: null, code: 0]
        int count = u2(p); p += 2
        count.times {
            String member = utf8[u2(p + 2)]
            int attrs = u2(p + 6); p += 8
            attrs.times {
                long len = u4(p + 2)
                if (methods && utf8[u2(p)] == 'Code') {
                    long code = u4(p + 10)
                    if (code > best.code) best = [name: "${className}.${member}", code: code]
                }
                p += 6 + (int) len
            }
        }
        return best
    }
    skipMembers(false)
    return [name: className, cp: cp, method: skipMembers(true)]
}
if (selfTest) {
    def binding = new Binding([checkFile: checkFile, isAllowed: isAllowed, repoRoot: repoRoot, resolverClass: resolverClass,
        baselineRaises: this.&baselineRaises, readBaseline: this.&readBaseline, checkBaselines: this.&checkBaselines,
        parseArgs: this.&parseArgs, measureBase: measureBase, lowerBaseline: this.&lowerBaseline,
        formatBaseline: this.&formatBaseline, checkedClasses: { CHECKED_CLASSES },
        setBaseline: { Map m -> CLASS_CP_BASELINE = m }, setBaseCounts: { Map m -> BASE_COUNTS = m }, setBaseRef: { String r -> BASE_REF = r }])
    System.exit(new GroovyShell(binding).evaluate(new File(repoRoot, 'ci/groovy24-parse/fixtures.groovy')) as int)
}
String baseRoot = System.getenv('CLASS_CP_BASE_ROOT')
int rc = 0
if (baseRoot && new File(baseRoot).isDirectory()) inputs.each { rc |= measureBase(it, repoRoot, new File(baseRoot)) }
inputs.each { rc |= checkFile(it) }
rc |= checkBaselines(CLASS_CP_BASELINE, CHECKED_CLASSES, baseRoot, BASE_REF, System.getenv('GITHUB_EVENT_NAME'), allFiles)
if (opts.lower) {
    if (rc) {
        System.err.println "FAIL (class-size baseline not lowered): a check above failed"
        System.exit(rc)
    }
    Map lowered = lowerBaseline(CLASS_CP_BASELINE, MAX_COUNTS)
    if (lowered == CLASS_CP_BASELINE) {
        println "OK   (class-size baseline): every entry already matches its measured size; nothing to lower"
    } else {
        baselineFile.setText(formatBaseline(lowered), 'UTF-8')
        println "LOWERED class-size baseline: ${CLASS_CP_BASELINE} -> ${lowered}"
    }
}
System.exit(rc)
