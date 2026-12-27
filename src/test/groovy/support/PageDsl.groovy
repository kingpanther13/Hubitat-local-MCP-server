package support

/**
 * The page calls an app's page method makes, answered as the hub answers them: dynamicPage returns
 * the page Map, whose sections carry every declared input. Live entry for
 * {@code input "numA", "number", title: "Num A", range: "1..50", defaultValue: 5}:
 * {"description":"Click to set","multiple":false,"title":"Num A","required":false,"name":"numA",
 * "type":"number","ttsFriendly":"false","range":"1..50","defaultValue":5,"element":"input"}.
 * Options stay as declared. Paragraphs, links and child-app rows are not recorded.
 */
class PageDsl {
    private Map page
    private Map section

    Map dynamicPage(Map options, Closure contents) {
        Map built = [sections: []] + options
        page = built
        contents.call()
        return built
    }

    /** Every section(...) overload ends in its contents closure. */
    void section(List args) {
        section = [input: []]
        page.sections << section
        (args[-1] as Closure).call()
    }

    /** input(options), input(name, type) and input(options, name, type). */
    void input(List args) {
        Map options = (args.find { it instanceof Map } ?: [:]) as Map
        List named = args.findAll { it instanceof CharSequence }
        Map entry = [description: 'Click to set', multiple: false, required: false, name: null, type: null, ttsFriendly: 'false'] + options
        if (named) entry += [name: named[0].toString(), type: named[1].toString()]
        section.input << (entry + [element: 'input'])
    }
}
