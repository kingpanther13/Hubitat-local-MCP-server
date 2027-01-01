library(name: "McpDiscoveryLib", namespace: "mcp", author: "kingpanther13", description: "Tool discovery implementations (hub_search_tools + the hub_get_tool_guide dispatcher) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

def toolSearchTools(args) {
    def query = args.query
    if (!(query instanceof CharSequence)) throw new IllegalArgumentException("query must be a string of keywords, e.g. 'zigbee radio'.")
    def queryTokens = bm25Tokenize(query.toString())
    if (!queryTokens) {
        throw new IllegalArgumentException("query must hold at least one word of two or more letters (a-z) or digits, e.g. 'zigbee radio' or 'delete app'.")
    }
    int maxResults = _intArg(args?.maxResults, "maxResults", 5, 1, 1000)
    _cleanupRetiredToolState()

    // The index (full corpus + per-doc tokens, index-aligned) is a pure function of the static
    // tool surface (definitions, gateway config, display meta) and lives in a class static, not in
    // atomicState: persisted, the two lists were ~244 KB of app state, and Hubitat re-serialises app
    // state on every execution, so every tool call paid for the search index. A static rebuilds
    // once per class load (a code deploy, a hub reboot) or when updated() clears it on a settings
    // save, and is otherwise free. Visibility filtering is applied per request so toggle changes
    // take effect without touching the index.
    //
    // The content fingerprint is what decides freshness: a code deploy recompiles the class
    // without firing updated(), contributors cannot bump currentVersion() (bot-only), so a version
    // stamp cannot tell a changed description from an unchanged one. On a warm class the
    // fingerprint is memoized, so the hit path does no catalog work at all; when it must be
    // computed, the catalog is walked ONCE and handed to both the fingerprint and the rebuild.
    def allDefs = null
    // The catalog differs with the legacy engine's visibility, so the memo names the one it describes.
    String corpusFp = TOOL_SEARCH_CORPUS_FP
    if (!corpusFp?.startsWith(_toolMetadataKey("corpus") + "=")) {
        allDefs = getAllToolDefinitions()
        corpusFp = toolSearchCorpusFingerprint(allDefs)
        TOOL_SEARCH_CORPUS_FP = corpusFp
    }
    def corpus = null
    def docTokensAll = null
    synchronized (TOOL_SEARCH_INDEX) {
        if (TOOL_SEARCH_INDEX.fingerprint != corpusFp || !(TOOL_SEARCH_INDEX.corpus instanceof List) ||
                !(TOOL_SEARCH_INDEX.tokens instanceof List) || TOOL_SEARCH_INDEX.tokens.size() != TOOL_SEARCH_INDEX.corpus.size()) {
            def built = buildToolSearchCorpus(allDefs)
            // Tokenize every corpus entry once, in corpus order, so tokens[i] is the tokenization
            // of corpus[i]. Plain List<List<String>> (sandbox-safe; whole-value single assignment).
            def tokens = built.collect { bm25Tokenize(_bm25DocText(it)) }
            TOOL_SEARCH_INDEX.clear()
            TOOL_SEARCH_INDEX.putAll([fingerprint: corpusFp, corpus: built, tokens: tokens])
        }
        corpus = TOOL_SEARCH_INDEX.corpus
        docTokensAll = TOOL_SEARCH_INDEX.tokens
    }

    // The rest runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        // The same getHiddenToolNames() filter as getToolDefinitions() (masters, legacy engine toggles, overrides), so search never surfaces an uncallable tool.
        def searchHideByName = getHiddenToolNames()
        // Corpus and cached tokens are filtered by the same index, so docTokens[k] stays the tokens of visibleCorpus[k].
        def visibleCorpus = []
        def docTokens = []
        corpus.eachWithIndex { entry, i ->
            if (searchHideByName.contains(entry.name)) return
            visibleCorpus << entry
            docTokens << docTokensAll[i]
        }

        // BM25 scoring (the query was tokenized by the argument check; docs come from the cache above)
        def scores = bm25Score(docTokens, queryTokens)

        // Rank and return top results
        def ranked = []
        scores.eachWithIndex { score, idx ->
            if (score > 0) ranked << [index: idx, score: score]
        }
        ranked.sort { -it.score }
        // Dedup by tool name: a tool listed in more than one gateway (multi-gateway
        // membership) yields one corpus entry per membership and would otherwise
        // occupy several result slots for the same tool. Keep the highest-scoring
        // entry per tool (ranked is already sorted by descending score).
        def seenSearchNames = [] as Set
        ranked = ranked.findAll { r ->
            def nm = visibleCorpus[r.index].name
            if (seenSearchNames.contains(nm)) return false
            seenSearchNames << nm
            return true
        }
        if (ranked.size() > maxResults) ranked = ranked.take(maxResults)

        def gatewayConfig = getGatewayConfig()
        def displayMeta = getToolDisplayMeta()
        def results = ranked.collect { r ->
            def tool = visibleCorpus[r.index]
            def entry = [
                tool: _externalToolName(tool.name as String),
                description: _withGuideFirst(tool.name as String, tool.description as String),
                relevance: Math.round(r.score * 100) / 100.0
            ]
            // Defensive: a corpus entry can lack a title if a gateway lists a tool name
            // with no display-meta entry (the rebuild guard above already self-heals the
            // pre-title cached-corpus case).
            if (tool.title) entry.title = tool.title
            if (tool.gateway) {
                // Keep cached ranking vocabulary stable, but disclose only currently available routing context.
                def config = gatewayConfig.get(tool.gateway)
                def intro = _visibleGatewayIntro(tool.gateway, gatewayConfig, searchHideByName, displayMeta)
                entry.description = _withGuideFirst(tool.name as String, "${config.summaries.get(tool.name) ?: ''} [${intro}]".toString())
                entry.gateway = _externalToolName(tool.gateway as String)
                entry.callAs = "Call via ${_externalToolName(tool.gateway as String)}(tool=\"${_externalToolName(tool.name as String)}\", args={...})"
            } else {
                entry.callAs = "Call directly: ${_externalToolName(tool.name as String)}({...})"
            }
            return entry
        }

        return [
            query: query,
            resultsCount: results.size(),
            // Count DISTINCT tools, not corpus rows: a tool in N gateways (the
            // read/write split lists every read in both a hub_read_* and a
            // hub_manage_* gateway) yields N corpus entries, so visibleCorpus.size()
            // over-reports the tool count. results is deduped by name the same way.
            totalToolsSearched: visibleCorpus*.name.toSet().size(),
            results: results
        ]
    }.call(null)
}

// Content fingerprint of everything the BM25 corpus tokenizes -- tool names, descriptions,
// param keys, friendly titles, gateway summaries and search hints. Walks the same three
// sources buildToolSearchCorpus does, folding each field into a 64-bit rolling hash rather
// than materializing the ~98 KB concatenation of this catalog, and skipping the per-entry
// regex tokenize and corpus map allocation. Returns the catalog's
// legacy-engine visibility and the hash.
//
// A hash admits collisions that exact string equality would not: two different catalogs can
// in principle fold to the same value, and no field framing changes that. Accepted here --
// the cost of a collision is one stale corpus until the next code deploy, against walking
// and holding ~98 KB on a memory-constrained hub. The length-prefixing in _fpField is a
// separate concern: it stops adjacent fields from being reordered or re-split into the same
// input, which is a structural ambiguity rather than a hash property.
//
// NOT pure: applyDescriptionTransform rewrites the
// descriptions of the defs list IN PLACE. A caller that passes its own list gets it back
// already stripped, and a later applyDescriptionTransform(defs, true) on that same list is a
// no-op -- which would ship every [[FLAT_TRIM]] block inline and blow the flat catalog's
// size cap. Pass a list you do not intend to strip again, or fetch a fresh one.
def toolSearchCorpusFingerprint(List defs = null) {
    long h = 17L
    def displayMeta = getToolDisplayMeta()
    applyDescriptionTransform(defs ?: getAllToolDefinitions(), false, false).each { toolDef ->
        h = _fpField(h, toolDef.name as String)
        h = _fpField(h, displayMeta[toolDef.name]?.title)
        h = _fpField(h, toolDef.description)
        h = _fpField(h, toolDef.inputSchema?.properties?.keySet()?.join(','))
    }
    getGatewayConfig().each { gwName, config ->
        h = _fpField(h, gwName as String)
        h = _fpField(h, config.description)
        config.tools.each { toolName ->
            h = _fpField(h, toolName as String)
            h = _fpField(h, config.summaries?."${toolName}")
            h = _fpField(h, config.searchHints?."${toolName}")
        }
    }
    // Include representative field-template and tokenizer output in the cold-build fingerprint.
    // Token-list length checks cannot detect changed token content. Probe both the tokenizer
    // and searchable-field template, whose changes need not alter corpus text or list length.
    h = _fpField(h, bm25Tokenize(_bm25DocText(
        [name: 'hub_x-1', title: 'A_b', description: 'cd', params: 'ef', hints: 'gh',
         gateway: 'ij'])).join(','))
    return "${_toolMetadataKey('corpus')}=${h}".toString()
}

// The exact text a corpus entry contributes to its tokens. Shared by the tokenize line and
// the fingerprint probe so the two cannot drift -- if this template changes, the fingerprint
// changes with it.
private String _bm25DocText(entry) {
    return "${entry.name} ${entry.title ?: ''} ${entry.description} ${entry.params ?: ''} ${entry.hints ?: ''}"
}

// Cold builds fold fields without allocating a concatenated catalog (~98 KB in the original
// audit); warm searches reuse the memoized fingerprint. Include each field's
// length so delimiter text such as "source|sourceFile|importUrl" cannot erase field boundaries.
private long _fpField(long h, value) {
    String s = (value == null) ? "" : value.toString()
    // String.hashCode(), not a hand-rolled character loop. Nothing here is @CompileStatic,
    // so every charAt/cast/multiply is a sandbox-intercepted dynamic dispatch -- spelling
    // this out by hand over the ~98 KB catalog is order 10^5 dispatches in one request, on
    // the first search after every deploy, in a tool with no budget or continuation escape
    // hatch. The JDK's own hash has the same collision profile for ~2 dispatches per field.
    h = h * 31L + s.length()
    return h * 31L + s.hashCode()
}

// Build a flat list of all tools (core + proxied) with gateway attribution
private buildToolSearchCorpus(List defs = null) {
    def gatewayConfig = getGatewayConfig()
    def proxiedNames = gatewayConfig.values().collectMany { it.tools } as Set
    // Strip [[FLAT_TRIM]] marker tokens before BM25 corpus build -- the markers
    // shouldn't show up as searchable tokens, but the wrapped capability lists
    // SHOULD (so hub_search_tools still matches "switch motion contact").
    def allDefs = applyDescriptionTransform(defs ?: getAllToolDefinitions(), false, false)
    def allDefsMap = allDefs.collectEntries { [(it.name): it] }
    // Friendly names join the searchable text: a title can add tokens the bare
    // name and description lack, and the tokenizer does not stem.
    def displayMeta = getToolDisplayMeta()

    def corpus = []

    // Core tools (not behind a gateway)
    allDefs.each { toolDef ->
        if (!proxiedNames.contains(toolDef.name)) {
            def params = toolDef.inputSchema?.properties?.keySet()?.join(" ") ?: ""
            corpus << [name: toolDef.name, title: displayMeta[toolDef.name]?.title, description: toolDef.description?.replaceAll(/\n+/, ' ')?.trim(), params: params, gateway: null]
        }
    }

    // Gateway sub-tools (with search hints for synonym matching)
    gatewayConfig.each { gwName, config ->
        config.tools.each { toolName ->
            def summary = config.summaries[toolName] ?: ""
            def hints = config.searchHints?."${toolName}" ?: ""
            def fullDef = allDefsMap[toolName]
            def params = fullDef?.inputSchema?.properties?.keySet()?.join(" ") ?: ""
            corpus << [name: toolName, title: displayMeta[toolName]?.title, description: "${summary} [${config.description}]", params: params, hints: hints, gateway: gwName]
        }
    }

    return corpus
}

// BM25 tokenizer: lowercase, split on non-alphanumeric, drop tokens < 2 chars
private bm25Tokenize(String text) {
    if (!text) return []
    return text.toLowerCase().split(/[^a-z0-9]+/).findAll { it.length() > 1 }
}

// BM25 Okapi scoring
private String _bm25Key(String token) {
    // Keep document, term, and query keys in the same namespace. This prefix
    // predates Map.get/put and preserves the existing token representation.
    return "t_${token}".toString()
}

private bm25Score(List<List<String>> docTokens, List<String> queryTokens) {
    def k1 = 1.5
    def b = 0.75
    def n = docTokens.size()

    if (n == 0) return []

    // Document lengths and average
    def docLengths = docTokens.collect { it.size() }
    def avgDl = docLengths.sum() / (double) n
    if (avgDl == 0) return new double[n] as List

    // Document frequency: how many docs contain each token. Preserve the token
    // namespace while using Map methods to avoid sandbox property resolution.
    def df = [:]
    docTokens.each { tokens ->
        tokens.toSet().each { token ->
            def k = _bm25Key(token)
            df.put(k, (df.get(k) ?: 0) + 1)
        }
    }

    // Score each document
    def scores = new double[n]
    docTokens.eachWithIndex { tokens, docIdx ->
        // Term frequency for this doc
        def tf = [:]
        tokens.each { t -> def k = _bm25Key(t); tf.put(k, (tf.get(k) ?: 0) + 1) }

        def dl = docLengths[docIdx]
        double score = 0.0

        queryTokens.each { rawQt ->
            def qt = _bm25Key(rawQt)
            def termFreq = tf.get(qt) ?: 0
            if (termFreq > 0) {
                def docFreq = df.get(qt) ?: 0
                def idf = Math.log((n - docFreq + 0.5) / (docFreq + 0.5) + 1.0)
                def num = termFreq * (k1 + 1)
                def den = termFreq + k1 * (1 - b + b * dl / avgDl)
                score += idf * num / den
            }
        }

        scores[docIdx] = score
    }

    return scores as List
}

def toolGetToolGuide(section, cursor = null, Map apiDocs = null) {
    // apiDocs: {platformApiSearch?, platformApiPage?} -- the hub's own API documentation.
    // Checked before any truthiness test: 0, false, [] and {} would otherwise read as "omitted".
    if (section != null && !(section instanceof CharSequence)) throw new IllegalArgumentException("section must be a string, e.g. 'hub_admin_write_system'.")
    ["platformApiSearch", "platformApiPage"].each { k ->
        if (apiDocs?.get(k) != null && !(apiDocs[k] instanceof CharSequence)) throw new IllegalArgumentException("${k} must be a string.")
    }
    if (apiDocs?.platformApiSearch != null || apiDocs?.platformApiPage != null) {
        if (section) throw new IllegalArgumentException("section and platformApiSearch / platformApiPage are separate lookups; send one.")
        if (apiDocs.platformApiSearch != null && apiDocs.platformApiPage != null) {
            throw new IllegalArgumentException("Send platformApiSearch or platformApiPage, not both: search first, then open a pageId it returns.")
        }
        return (apiDocs.platformApiPage != null) ? _platformApiPage(apiDocs.platformApiPage.toString(), cursor)
                                                    : _platformApiSearch(apiDocs.platformApiSearch.toString(), cursor)
    }
    def sections = _servedGuideSections()
    def subSections = getToolGuideSubSections()

    if (section) {
        def key = section.toString().toLowerCase().replaceAll(/[^a-z_]/, "_")
        if (sections.containsKey(key)) {
            def result = [success: true, section: key]
            // Sub-keys of an oversized parent (issue #392): advertise them on the parent's own
            // response so the next call can be the narrow one, without a trip to the schema.
            if (subSections.containsKey(key)) result.subSections = subSections[key].keySet().toList()
            return _withGuidePage(result, _guideSectionServed(key, sections.get(key)), cursor)
        }
        def sub = guideSubSectionLookup(key)
        if (sub) {
            // Siblings, not just the parent: a caller that landed on the wrong sub-key needs the narrow
            // alternatives -- naming only the parent sends it back to the fetch this split avoids.
            def result = [
                success: true,
                section: key,
                parentSection: sub.parent,
                subSections: subSections[sub.parent].keySet().toList(),
                note: "Part of the '${sub.parent}' section. A sibling sub-key may hold what you need; hub_get_tool_guide(section='${sub.parent}') returns all of it.".toString()
            ]
            return _withGuidePage(result, _guideSectionServed(key, sub.content), cursor)
        }
        throw new IllegalArgumentException("Unknown section: ${section}. Sections: ${sections.keySet().join(', ')}. Sub-sections: ${subSections.collect { k, v -> v.keySet().join(', ') }.join(', ')}.")
    }

    // Full guide. It does not fit one response and never has (issue #392), so this pages instead
    // of tripping the size guard -- the caller gets real content plus the whole key space to
    // narrow with, and nextCursor when it wants the rest. Keys are served per section only.
    def fullGuide = "Acknowledgment keys are published only when a single section is read.\n\n" +
        sections.collect { k, v -> v }.join("\n\n---\n\n")
    def result = [
        success: true,
        section: "full",
        availableSections: sections.keySet().toList(),
        availableSubSections: subSections.collectEntries { k, v -> [(k): v.keySet().toList()] }
    ]
    return _withGuidePage(result, fullGuide, cursor, fullGuidePageChars())
}

private Map _platformApiSearch(String query, cursor) {
    // The hub's own Groovy API reference (firmware 2.5.2+, Settings > For Developers > API
    // documentation), served from /developer-docs. A search downloads and parses the whole index
    // (several MB) on every call and returns only ranked matches (methods and properties), 25 per
    // page; a class page returns its members 40 per page.
    def terms = query.toLowerCase().split(/\s+/).findAll { it }
    if (!terms) throw new IllegalArgumentException("platformApiSearch needs at least one word, e.g. 'eventsBetween' or 'hub variable'.")
    def index
    try {
        def raw = hubInternalGet("/developer-docs/index.json", null, 60)
        index = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
    } catch (Exception e) {
        mcpLogError("discovery", "API documentation index read failed", e)
        def out = [success: false, error: "Could not read the hub's API documentation index: ${e.message}"]
        if (_hubFirmwareBefore("2.5.2")) out.note = "The on-hub API documentation needs firmware 2.5.2 or later."
        return out
    }
    if (!(index instanceof Map) || !(index.pages instanceof List)) {
        return [success: false, error: "The hub's API documentation index has an unexpected shape."]
    }
    def hits = []
    index.pages.each { pg ->
        if (!(pg instanceof Map)) return
        // Apps, drivers and shared APIs outrank the many protocol (Z-Wave/Zigbee/Matter) pages.
        int sectionBoost = (pg.section == "protocols") ? 0 : 3
        String pageText = "${pg.id} ${pg.label} ${pg.className} ${pg.topic}".toLowerCase()
        if (terms.every { pageText.contains(it) }) {
            hits << [score: 3 + sectionBoost, pageId: pg.id, className: pg.className, label: pg.label, section: pg.section, kind: "page", usage: pg.usage]
        }
        _platformApiMembers(pg).each { m ->
            String name = (m.name ?: "").toString()
            String lname = name.toLowerCase()
            String text = "${name} ${m.signature ?: m.type} ${m.summary} ${pg.className} ${pg.label}".toLowerCase()
            if (!terms.every { text.contains(it) }) return
            // An exact member-name term ranks first, then a name holding every term.
            int score = sectionBoost
            if (terms.any { it == lname }) score += 4
            else if (terms.every { lname.contains(it) }) score += 2
            hits << [score: score, pageId: pg.id, className: pg.className, label: pg.label, section: pg.section, kind: m.kind,
                     name: name, signature: m.signature, type: m.type, summary: m.summary?.toString()?.take(400)]
        }
    }
    (index.guides instanceof List ? index.guides : []).each { g ->
        if (g instanceof Map && terms.every { "${g.title} ${g.summary}".toLowerCase().contains(it) }) {
            hits << [score: 1, kind: "guide", label: g.title, summary: g.summary, url: g.url]
        }
    }
    hits = hits.sort { -(it.score as int) }.collect { h -> h.findAll { k, v -> k != "score" && v != null } }
    def paged = _paginateList(hits, cursor != null ? cursor : "", 25, "hub_get_tool_guide")
    def out = [success: true, platformApiSearch: query, contentRevision: index.contentRevision, total: hits.size(), matches: paged.page]
    out.note = hits ? "Open a class with hub_get_tool_guide(platformApiPage=<pageId>) for full method descriptions. Methods the sandbox restricts to system apps are not marked; probe before relying on one." :
                      "No match. Search a method or class name, e.g. 'getHubFiles', 'DeviceWrapper', 'hub variable'."
    if (paged.nextCursor != null) out.nextCursor = paged.nextCursor
    return out
}

private Map _platformApiPage(String pageId, cursor) {
    // In a closure, whose own class carries the call sites: the app class may not grow.
    return {
        if (!(pageId ==~ /[a-z0-9][a-z0-9-]*/)) throw new IllegalArgumentException("platformApiPage must be a pageId from platformApiSearch, e.g. 'api-com-hubitat-app-devicewrapper'.")
        def pg
        try {
            def raw = hubInternalGet("/developer-docs/${pageId}.json", null, 30)
            pg = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        } catch (Exception e) {
            mcpLogError("discovery", "API documentation page read failed", e)
            return [success: false, error: "Could not read API documentation page '${pageId}': ${e.message}",
                    note: "Check the pageId with hub_get_tool_guide(platformApiSearch=...)." + (_hubFirmwareBefore("2.5.2") ? " The on-hub API documentation needs firmware 2.5.2 or later." : "")]
        }
        if (!(pg instanceof Map) || !(pg.get("methods") instanceof List)) return [success: false, error: "API documentation page '${pageId}' has an unexpected shape."]
        // Properties first, then methods, paged together. A description past 20,000 characters is cut
        // (descriptionTruncated), so a single-member page stays near the ~60 KB budget.
        def members = _platformApiMembers(pg).collect { m ->
            def text = (m.descriptionMarkdown ?: m.summary)?.toString()?.trim()
            def entry = [kind: m.kind, name: m.name, signature: m.signature, type: m.type, description: text?.take(20000)].findAll { k, v -> v != null }
            if (text && text.length() > 20000) entry.descriptionTruncated = true
            entry
        }
        // 40 members a page, fewer when their descriptions would push a page past ~60 KB.
        def pageCursor = (cursor != null) ? cursor : ""
        def paged = _paginateList(members, pageCursor, 40, "hub_get_tool_guide")
        while (paged.page.size() > 1 && groovy.json.JsonOutput.toJson(paged.page).length() > 60000) {
            paged = _paginateList(members, pageCursor, paged.page.size() - 1, "hub_get_tool_guide")
        }
        def byKind = paged.page.groupBy { it.kind == "property" ? "properties" : "methods" }
        int propCount = members.count { it.kind == "property" } as int
        def out = [success: true, pageId: pg.id, className: pg.className, label: pg.label, section: pg.section, topic: pg.topic, usage: pg.usage,
                   extendsClass: pg.extendsClass, extendsPageId: pg.extendsPageId, extendsPageIds: pg.extendsPageIds,
                   totalProperties: propCount, totalMethods: members.size() - propCount,
                   properties: byKind.get("properties") ?: [], methods: byKind.get("methods") ?: []]
        if (paged.nextCursor != null) out.nextCursor = paged.nextCursor
        return out
    }.call()
}

// A page's properties then its methods, each a Map with kind set. Read with Map.get: the sandbox
// blocks `methods` and `properties` as properties.
private List _platformApiMembers(Map pg) {
    def out = []
    [properties: "property", methods: "method"].each { key, kind ->
        def list = pg.get(key)
        (list instanceof List ? list : []).each { m -> if (m instanceof Map) out << (m.kind ? m : m + [kind: kind]) }
    }
    return out
}

// Attach `content` to a guide result, paging it when it cannot fit one response. A payload that
// fits comes back whole and keeps the shape every section call has today -- no nextCursor, no
// offset. Only an actually-split payload gains the pagination fields.
private Map _withGuidePage(Map result, content, cursor, int pageChars = guidePageChars()) {
    def paged = paginateGuideContent(content, cursor, pageChars)
    result.content = paged.content
    if (paged.nextCursor != null || paged.offset > 0) {
        result.offset = paged.offset
        result.totalChars = paged.totalChars
    }
    // ABSENT, never present-and-null, on the last page: the repo's cursor contract is "iterate
    // nextCursor until absent", and a client that tests key presence would hand null back, land on
    // page 1 again, and loop forever with no error.
    if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    return result
}

def _getAllToolDefinitions_partDiscovery() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = {
        // Every section key, each oversized parent followed by its sub-keys. The sections are literals, so this is cheap.
        def guideSubs = getToolGuideSubSections()
        def guideKeys = getToolGuideSections().keySet().collectMany { k -> [k] + (guideSubs.get(k)?.keySet() ?: []) }
        return [
            // Tool Guide
            [
                name: "hub_get_tool_guide",
                description: "Get the deep-reference guide for an MCP tool topic[[FLAT_TRIM]] (exhaustive capability tables, wire formats, worked examples)[[/FLAT_TRIM]]. Read a write tool's section before calling it: that section publishes the acknowledgment key the best-practice gate requires, and best_practice_reference maps each write tool to its section. A `<parent>_<part>` key (e.g. hub_admin_write_devices) returns that part of its parent section.[[FLAT_TRIM]] A parent's response lists its own sub-keys.[[/FLAT_TRIM]] Prefer a section: omitting it returns the key list and the first page of the whole guide (pages via nextCursor)[[FLAT_TRIM]], the largest response this tool produces, so on a timeout retry a specific section[[/FLAT_TRIM]].[[FLAT_TRIM]] platformApiSearch / platformApiPage read the hub's own Groovy API documentation instead.[[/FLAT_TRIM]]",
                inputSchema: [
                    type: "object",
                    properties: [
                        section: [type: "string", description: "A section or sub-section key.", enum: guideKeys],
                        cursor: [type: "string", description: "Continue a paged payload: pass the prior call's nextCursor. Omit otherwise -- a cursor is rejected on a payload that fit one response."],
                        platformApiSearch: [type: "string", description: "[[FLAT_TRIM]]Instead of a section: search the hub's Groovy API docs, e.g. 'eventsBetween'.[[/FLAT_TRIM]]"],
                        platformApiPage: [type: "string", description: "[[FLAT_TRIM]]Instead of a section: one API docs class page by pageId.[[/FLAT_TRIM]]"]
                    ]
                ]
            ],
            [
                name: "hub_search_tools",
                description: "Search all MCP tools by keywords in their names, titles, descriptions and parameters. Each match says how to call it, through its gateway or directly. Use when unsure which gateway holds the tool you need.",
                inputSchema: [
                    type: "object",
                    properties: [
                        query: [type: "string", description: "Search words, e.g. 'zigbee radio', 'delete app', 'room management'."],
                        maxResults: [type: "integer", minimum: 1, maximum: 1000, description: "Max results. Default: 5.", default: 5]
                    ],
                    required: ["query"]
                ]
            ],
        ]
    }
    return defs()
}

def _readOnlyToolNames_partDiscovery() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Meta
        "hub_get_tool_guide", "hub_search_tools"
    ]
}

def _toolDisplayMeta_partDiscovery() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        // Reference
        hub_get_tool_guide: [title: "Get Tool Guide", summary: "Deep-reference guide for MCP tool topics, plus search of the hub's own Groovy API documentation."],
        hub_search_tools: [title: "Search Tools", summary: "Search all MCP tools by keywords."]
    ]
}
