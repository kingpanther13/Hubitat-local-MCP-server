package server

import groovy.json.JsonSlurper
import support.ToolSpecBase

/**
 * Issue #392: the documented no-section hub_get_tool_guide call -- "omit only to fetch the full
 * guide / discover the available keys" -- could never return content. The guide is ~188 KB against
 * the then 120,000-byte tools/call cap, so that call tripped the response-size guard and the
 * caller got NOTHING: no content, no key list, no way forward except reading the enum.
 *
 * It now pages. The cap assertions here go through handleMcpRequest, so they are measured by the
 * REAL guard in handleToolsCall against the REAL envelope (jsonRpcResult stamps resultType and the
 * serverInfo _meta, and the result is JSON-encoded twice) rather than a stand-in built here.
 */
class ToolGuidePaginationSpec extends ToolSpecBase {

    /** Drive the tool through the production tools/call envelope, so the response-size guard,
     *  the jsonRpcResult decoration and the executeTool dispatch line are all the real ones. */
    private Map dispatch(Map args) {
        def envelope = mcpDriver.callTool('hub_get_tool_guide', args)
        def text = envelope?.result?.content?.getAt(0)?.text as String
        return [envelope: envelope,
                text: text,
                payload: text ? new JsonSlurper().parseText(text) as Map : null]
    }

    def "the no-section call returns content through the real dispatch path instead of the size guard"() {
        when: 'the documented discovery call, driven end to end'
        def first = dispatch([:])

        then: 'the size guard did not fire -- this is the whole point of the change'
        first.payload.responseTooLarge == null
        first.payload.success == true
        first.payload.section == 'full'
        (first.payload.content as String).length() > 0

        and: 'discovering the key space -- the documented purpose -- is served on the very first page'
        (first.payload.availableSections as List).contains('hub_admin_write')
        (first.payload.availableSubSections['hub_admin_write'] as List).contains('hub_admin_write_devices')

        and: 'the caller is told there is more, and how to get it'
        first.payload.nextCursor != null
        first.payload.offset == 0
        (first.payload.totalChars as Integer) > (first.payload.content as String).length()

        and: 'a page stays within the full guide page size'
        (first.payload.content as String).length() <= script.fullGuidePageChars()
    }

    def "walking nextCursor through dispatch reassembles the guide, every page inside the real cap"() {
        given:
        settingsMap.enableCustomRuleEngine = true  // the whole guide, the legacy engine's section included
        def pages = []
        def cursor = null
        def guard = 0

        when: 'iterate until the tool stops handing back a cursor'
        while (guard++ < 50) {
            def page = dispatch(cursor == null ? [:] : [cursor: cursor])
            assert page.payload.responseTooLarge == null :
                "page at offset ${page.payload.offset} tripped the response-size guard: ${page.payload}"
            assert page.payload.success == true
            pages << (page.payload.content as String)
            cursor = page.payload.nextCursor
            if (cursor == null) break
        }

        then: 'the traversal terminates and loses nothing -- concatenated pages are the whole guide, byte for byte'
        cursor == null
        pages.size() > 1
        pages.join('') == 'Acknowledgment keys are published only when a single section is read.\n\n' +
            script.getToolGuideSections().collect { k, v -> v }.join('\n\n---\n\n')

        and: 'no section key rides the full guide'
        !pages.join('').contains('I-HAVE-READ-THE-GUIDE')
    }

    def "the last page omits nextCursor entirely -- a present-but-null key loops a contract-following client forever"() {
        given: 'walk to the final page'
        def page = dispatch([:])
        def guard = 0
        while (page.payload.nextCursor != null && guard++ < 50) {
            page = dispatch([cursor: page.payload.nextCursor])
        }

        expect: 'the key is ABSENT, not null: a client that tests presence would hand null back and get page 1 again'
        !(page.payload as Map).containsKey('nextCursor')
        !page.text.contains('nextCursor')

        and: 'it is still recognisably a later page'
        (page.payload.offset as Integer) > 0
        page.payload.totalChars == page.payload.offset + (page.payload.content as String).length()
    }

    def "pages break on line boundaries and resume exactly where the previous page stopped"() {
        when:
        def first = dispatch([:])
        def second = dispatch([cursor: first.payload.nextCursor])

        then: 'a page never splits a markdown line'
        (first.payload.content as String).endsWith('\n')

        and: 'no gap and no overlap at the seam -- and the cursor actually reached the dispatcher'
        second.payload.offset == (first.payload.content as String).length()
        first.payload.nextCursor == second.payload.offset.toString()
        second.payload.totalChars == first.payload.totalChars
    }

    def "a newline just past the page size does not make the page one character too long"() {
        when:
        def page = script.paginateGuideContent('a' * 4 + '\n' + 'b' * 4 + '\n' + 'c' * 4, null, 9)
        then:
        page.content == 'a' * 4 + '\n'
        page.nextCursor == '5'
    }

    def "a section that fits one page is unchanged -- no cursor, no pagination bookkeeping"() {
        when: 'a named section that fits one page'
        def result = dispatch([section: 'hub_admin_write'])

        then: 'whole section (behind its acknowledgment key), and none of the pagination fields'
        (result.payload.content as String) == script._guideSectionServed('hub_admin_write', script.getToolGuideSections()['hub_admin_write'] as String)
        !(result.payload as Map).containsKey('nextCursor')
        !(result.payload as Map).containsKey('offset')
        !(result.payload as Map).containsKey('totalChars')
        result.payload.responseTooLarge == null
    }

    def "every section and sub-section returns whole in one response, under the real guard"() {
        given:
        settingsMap.enableCustomRuleEngine = true  // the whole guide, the legacy engine's section included
        def keys = (script.getToolGuideSections().keySet() as List) +
                   script.getToolGuideSubSections().values().collectMany { it.keySet().toList() }

        when:
        def defects = keys.findAll { key ->
            def r = dispatch([section: key])
            r.payload.responseTooLarge != null || r.payload.nextCursor != null ||
                r.payload.success != true || !(r.payload.content as String)
        }

        then: 'the split keeps every named key a single-response fetch; pagination is the backstop, not the norm'
        defects == []
    }

    def "a cursor aimed at a payload that was never paged is refused, not silently served headless"() {
        when: 'a cursor carried over from a full-guide walk, pointed at a section that fits one page'
        def result = dispatch([section: 'hub_admin_write', cursor: '5000'])

        then: 'refused as a caller error -- serving chars 5000.. would drop the head of the section with no signal'
        result.envelope.error == null
        result.envelope.result.isError == true
        (mcpDriver.parseInner(result.envelope).error as String).contains('fits one response')
    }

    def "a malformed cursor is a caller error, not a silent reset to page one"() {
        when:
        def bad = dispatch([cursor: 'not-a-number'])

        then:
        bad.envelope.result.isError == true
        (mcpDriver.parseInner(bad.envelope).error as String).contains('cursor')

        when: 'a cursor past the end of the guide'
        def far = dispatch([cursor: '99999999'])

        then:
        far.envelope.result.isError == true
        (mcpDriver.parseInner(far.envelope).error as String).contains('out of range')
    }

    def "native form guide is fetched explicitly through the public guide tool"() {
        when:
        def result = dispatch([section: 'set_rule_reference'])

        then:
        result.payload.success == true
        result.payload.content == script._guideSectionServed('set_rule_reference', script.getToolGuideSections()['set_rule_reference'] as String)
        !(result.payload as Map).containsKey('nextCursor')
        !(result.payload as Map).containsKey('offset')
        !(result.payload as Map).containsKey('totalChars')
        (result.payload.content as String).contains('hub_set_rule')
    }

    def "an empty cursor is the documented first page"() {
        expect:
        dispatch([cursor: '']).payload.content == dispatch([:]).payload.content
    }
}
