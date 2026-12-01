package server

import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import support.ToolSpecBase

/**
 * Tool result keys are camelCase, like the parameters (ToolParameterNamingSpec). Results are built
 * on many paths no spec reaches (error branches, partial failures), so this reads the source rather
 * than results: it parses the server and every library with Groovy's own parser and collects each
 * non-camelCase key the code writes -- a map literal's key or named argument, `x.key = `, `x['key'] = `
 * and `x.put('key', )`. Parsing (not grepping) keeps text inside strings, switch labels and ternaries out of it.
 * The shape is narrower than ToolParameterNamingSpec's: one capitalized word (HTTP headers and methods,
 * size units), a leading underscore (internal markers) and dots or brackets (hub input names) are the
 * source's own non-result keys, so only separators and multi-word PascalCase are flagged.
 * Keys that are not result keys are allowed below by what they are, each list with its reason.
 * Blind spots: a computed key ([(name): value], collectEntries); keys that are only read or listed as
 * strings (containsKey/remove arguments, `k in [...]`); the allow list is global, so a result key equal
 * to a tool, section or enum name passes. Not scanned: the legacy rule engine's child app (its
 * snake_case keys are the rule document's own type names, and that engine takes no new work) and the
 * e2e watchdog (test-hub tooling, never served to users).
 */
class ToolResultKeyNamingSpec extends ToolSpecBase {

    private static final String NOT_CAMEL = /[a-zA-Z][a-zA-Z0-9]*(?:[_-][a-zA-Z0-9]+)+|[A-Z][a-z0-9]+[A-Z][a-zA-Z0-9]*/

    // Maps keyed by these hold this app's own persisted data, never a result.
    private static final Set<String> STORES = ['state', 'atomicState', 'settings'] as Set

    // Sent to the hub, which names them: the legacy dashboard endpoints' request parameter.
    private static final Set<String> HUB_REQUEST_KEYS = ['access_token'] as Set

    static List<Map> nonCamelKeys(String name, String source) {
        CompilationUnit unit = new CompilationUnit()
        SourceUnit su = unit.addSource(name, source)
        unit.compile(Phases.CONVERSION)
        List<Map> found = []
        def note = { String key, int line, String how -> if (key ==~ NOT_CAMEL) found << [file: name, line: line, key: key, how: how] }
        def visitor = new ClassCodeVisitorSupport() {
            protected SourceUnit getSourceUnit() { su }

            void visitMapEntryExpression(MapEntryExpression entry) {
                if (entry.keyExpression instanceof ConstantExpression) note(entry.keyExpression.value?.toString(), entry.lineNumber, 'map key')
                super.visitMapEntryExpression(entry)
            }

            void visitBinaryExpression(BinaryExpression expr) {
                if (expr.operation.text == '=') {
                    def left = expr.leftExpression
                    if (left instanceof PropertyExpression && left.property instanceof ConstantExpression && !store(left.objectExpression)) {
                        note(left.propertyAsString, expr.lineNumber, 'assigned property')
                    } else if (left instanceof BinaryExpression && left.operation.text == '[' && left.rightExpression instanceof ConstantExpression && !store(left.leftExpression)) {
                        note(left.rightExpression.value?.toString(), expr.lineNumber, 'assigned subscript')
                    }
                }
                super.visitBinaryExpression(expr)
            }

            void visitMethodCallExpression(MethodCallExpression call) {
                def args = call.arguments instanceof TupleExpression ? call.arguments.expressions : []
                if (call.methodAsString == 'put' && args && args[0] instanceof ConstantExpression && !store(call.objectExpression)) {
                    note(args[0].value?.toString(), call.lineNumber, 'put')
                }
                super.visitMethodCallExpression(call)
            }

            private boolean store(def target) { target instanceof VariableExpression && target.name in STORES }
        }
        su.AST.classes.each { visitor.visitClass(it) }
        su.AST.statementBlock.visit(visitor)
        found
    }

    // Checked against the #include lines so a wrong working directory cannot shrink the scan to the server file.
    private static List<File> sources() {
        File server = new File('hubitat-mcp-server.groovy')
        List<File> libraries = (new File('libraries').listFiles() ?: [] as File[]).findAll { it.name.endsWith('.groovy') }.sort { it.name }
        Set<String> included = (server.getText('UTF-8') =~ /(?m)^[ \t]*#include[ \t]+(\S+)/).collect { it[1] } as Set
        Set<String> declared = libraries.collect { lib ->
            def m = lib.readLines('UTF-8')[0] =~ /library\(name:\s*"([^"]+)",\s*namespace:\s*"([^"]+)"/
            m.find() ? "${m.group(2)}.${m.group(1)}".toString() : lib.name
        } as Set
        assert included && declared == included
        [server] + libraries
    }

    // #include is the hub's paste directive, not Groovy; each library is parsed on its own.
    private static String parseable(File file) { file.getText('UTF-8').replaceAll(/(?m)^[ \t]*#include[ \t].*$/, '') }

    private static void enumValues(def schema, Set<String> into) {
        if (schema instanceof Map) {
            if (schema.enum instanceof List) into.addAll(schema.enum*.toString())
            schema.values().each { enumValues(it, into) }
        } else if (schema instanceof List) schema.each { enumValues(it, into) }
    }

    // Keys that are not result keys, by what they are:
    // tool and gateway names (the catalog, display and search maps are keyed by them);
    // guide section names (the section parameter's values); app type names (the appType values);
    // any value a parameter's enum lists (lookups keyed by the caller's choice, e.g. issueType).
    private Set<String> allowed() {
        Set<String> keys = [] as Set
        def tools = script.getAllToolDefinitions()
        keys.addAll(tools*.name)
        keys.addAll(script.getGatewayConfig().keySet()*.toString())
        keys.addAll(script.getToolGuideSections().keySet()*.toString())
        script.getToolGuideSubSections().values().each { keys.addAll(it.keySet()*.toString()) }
        keys.addAll(script._appTypeRegistry().keySet()*.toString())
        tools.each { enumValues(it.inputSchema, keys) }
        ['create', 'update', 'form'].each { enumValues(script._naOperationSchema(it), keys) }
        ['read', 'create', 'update', 'form'].each { enumValues(script._ndOperationSchema(it), keys) }
        keys + HUB_REQUEST_KEYS
    }

    def "every tool result key the server or its libraries write is camelCase"() {
        when:
        Set<String> ok = allowed()
        List<String> offenders = sources().collectMany { nonCamelKeys(it.name, parseable(it)) }
            .findAll { !(it.key in ok) }.collect { "${it.file}:${it.line} ${it.key} (${it.how})".toString() }

        then: 'rename to camelCase (appId, importUrl); there are no aliases, so update readers, guide, specs and e2e too'
        offenders == []
    }

    def "the scanner finds each way a key is written, and nothing inside strings, labels, stores or the shapes it allows"() {
        given:
        String planted = '''
            Map tool(Map args) {
                Map result = [success: true, map_key: 1, 'quoted_key': 2]
                result.assigned_prop = 3
                result['assigned_sub'] = 4
                result.put('put_key', 5)
                result << helper(named_arg: 9, rule_Id: 10, 'kebab-key': 11, PascalKey: 12, Cookie: 13, _marker: 14, 'mode[mode]': 15)
                def text = "not_a_key: 1 and [also_not: 2]"
                def guide = \'\'\'{"in_guide": true}\'\'\'
                switch (args.kind) { case 'case_label': break }
                def pick = args.flag ? 'ternary_value' : 'other_value'
                state.state_key = 6
                atomicState['atomic_key'] = 7
                return result + [nested: [[deep_key: 8]]]
            }
        '''

        expect: 'guards the guard: a scanner that silently missed a form would pass everything'
        nonCamelKeys('planted.groovy', planted).collect { "${it.key}:${it.how}" } ==
            ['map_key:map key', 'quoted_key:map key', 'assigned_prop:assigned property', 'assigned_sub:assigned subscript',
             'put_key:put', 'named_arg:map key', 'rule_Id:map key', 'kebab-key:map key', 'PascalKey:map key', 'deep_key:map key']
    }

    def "the allow lists are populated, so a rename cannot hide behind an empty list"() {
        when:
        Set<String> ok = allowed()

        then:
        ['hub_list_devices', 'hub_manage_rooms', 'slow_ops', 'builtin_app_tools_rules', 'rule_machine', 'agent_behavior'].every { it in ok }
        !('fields_applied' in ok)
    }
}
