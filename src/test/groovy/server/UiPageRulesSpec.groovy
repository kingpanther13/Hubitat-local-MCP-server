package server

import spock.lang.Unroll
import support.ToolSpecBase

/**
 * The page rules read from the hub's own template file. Expected values are what a browser showed on a live hub for the
 * same inputs; resources/hub2-source/main.js is the file that hub serves.
 */
class UiPageRulesSpec extends ToolSpecBase {
    private static String mainJs() { new File('resources/hub2-source/main.js').getText('UTF-8') }

    // The harness answers _uiPageRules itself, so the read is driven through the unstubbed method.
    private Map read(String js) { script._uiReadPageRules(js) as Map }

    def "number boxes carry the step and minimum the browser shows"() {
        expect:
        read(mainJs()).numbers == [number: [step: '1', min: '0'], decimal: [step: '0.01', min: null]]
    }

    @Unroll
    def "a #type input is drawn as required: #required, with options: #options"() {
        expect:
        script._uiDraws(type, 'required') == required
        script._uiDraws(type, 'options') == options

        where:
        type                | required | options
        'text'              | true     | false
        'number'            | true     | false
        'date'              | true     | false
        'time'              | true     | false
        'password'          | true     | false
        'textarea'          | true     | false
        'enum'              | true     | true
        'mode'              | true     | true
        'capability.switch' | true     | false
        'bool'              | false    | false
        'menu'              | false    | true
    }

    @Unroll
    def "a file that does not read as the template gives no rules: #label"() {
        expect:
        read(js) == [:]

        where:
        label               | js
        'empty'             | ''
        'another script'    | 'var a=function(){return 1};'
        'templates renamed' | mainJs().replace('l.input=n(', 'q.input=n(').replace('l.main=n(', 'q.main=n(')
    }

    @Unroll
    def "the page's verdict on #type #range = #value is #problem"() {
        expect:
        script._uiNavigationViolations([f: [type: type, range: range, required: required]], [f: value])*.problem == (problem ? [problem] : [])

        where:
        type      | range   | required | value    | problem
        'number'  | null    | false    | '-5'     | '-5 is below the minimum 0'
        'number'  | '-5..10' | false   | '-6'     | '-6 is below the minimum -5'
        'number'  | '-5..10' | false   | '-5'     | null
        'number'  | '1..*'  | false    | '0'      | '0 is below the minimum 1'
        'number'  | '1..*'  | false    | '5000'   | null
        'number'  | '1..10' | false    | '99'     | '99 is above the maximum 10'
        'number'  | null    | false    | '1.5'    | '1.5 is not a step of 1'
        'number'  | null    | false    | 'abc'    | "'abc' is not a number"
        'decimal' | null    | false    | '1.234'  | '1.234 is not a step of 0.01'
        'decimal' | null    | false    | '-1.23'  | null
        'decimal' | '0..1'  | false    | '2'      | '2 is above the maximum 1'
        'text'    | null    | true     | ''       | 'required but empty'
        'enum'    | null    | true     | ''       | 'required but empty'
        'bool'    | null    | true     | ''       | null
        'text'    | null    | false    | ''       | null
    }

    // The compiled method, past the harness's own answer.
    private Map fetch() { script.class.getMethod('_uiPageRules').invoke(script) as Map }

    private void forget() {
        def field = script.class.getDeclaredField('UI_PAGE_RULES')
        field.accessible = true
        field.get(null).clear()
    }

    def "the template file is read once and kept"() {
        given:
        forget()
        hubGet.register('/ui2/js/main.js') { params -> mainJs() }

        when:
        def first = fetch()
        def second = fetch()

        then:
        first.numbers.number.step == '1'
        second == first
        hubGet.calls*.path == ['/ui2/js/main.js']

        cleanup:
        forget()
    }

    def "a template file that cannot be fetched gives no rules and is asked for again"() {
        given:
        forget()
        int asked = 0
        hubGet.register('/ui2/js/main.js') { params -> asked++; throw new RuntimeException('status code: 404') }

        expect:
        fetch() == [:]
        fetch() == [:]
        asked == 2
    }

    def "without the rules nothing is refused and the reply says so"() {
        given:
        script.metaClass._uiPageRules = { -> [:] }

        expect:
        script._uiNavigationViolations([f: [type: 'number', range: '1..10', required: true]], [f: 'abc']) == []
        script._uiUncheckedNote().pageChecksNote.contains('could not be read')
    }

    def "with the rules the reply carries no note"() {
        expect:
        script._uiUncheckedNote() == [:]
    }
}
