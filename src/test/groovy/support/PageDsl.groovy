package support

/**
 * The page calls an app's page method makes, answered with what a hub returned for them: dynamicPage
 * returns the page Map, whose sections carry every declared input. Live entry for
 * {@code input "numA", "number", title: "Num A", range: "1..50", defaultValue: 5}:
 * {"description":"Click to set","multiple":false,"title":"Num A","required":false,"name":"numA",
 * "type":"number","ttsFriendly":"false","range":"1..50","defaultValue":5,"element":"input"}.
 * Options stay as declared. An input declared without a title came back titled "Which?" (bool, enum),
 * "Text" (text) or "Number" (decimal). A section's paragraphs are kept as their text under paragraphs.
 * Its body, hideable and hidden flags, links and child-app rows are not recorded.
 */
class PageDsl {
    private static final Map UNTITLED = [text: 'Text', decimal: 'Number']
    private Map page
    private Map section

    Map dynamicPage(Map options, Closure contents) {
        Map built = [sections: []] + options
        page = built
        contents.call()
        return built
    }

    /** Every section(...) overload ends in its contents closure; a title is a String or the title option. */
    void section(List args) {
        Map options = (args.find { it instanceof Map } ?: [:]) as Map
        def title = args.find { it instanceof CharSequence } ?: options.title
        section = [input: [], paragraphs: [], title: title?.toString() ?: '']
        page.sections << section
        (args[-1] as Closure).call()
    }

    /** paragraph(text) and paragraph(options, text). */
    void paragraph(List args) {
        section?.paragraphs?.add(args.find { it instanceof CharSequence }?.toString())
    }

    /** input(options), input(name, type) and input(options, name, type). */
    void input(List args) {
        Map options = (args.find { it instanceof Map } ?: [:]) as Map
        List named = args.findAll { it instanceof CharSequence }
        Map entry = [description: 'Click to set', multiple: false, title: 'Which?', required: false, name: null, type: null, ttsFriendly: 'false'] + options
        if (named) entry += [name: named[0].toString(), type: named[1].toString()]
        if (!options.containsKey('title')) entry.title = UNTITLED[entry.type?.toString()] ?: 'Which?'
        section.input << (entry + [element: 'input'])
    }
}
