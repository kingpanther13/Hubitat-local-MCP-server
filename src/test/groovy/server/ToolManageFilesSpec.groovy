package server

import groovy.json.JsonOutput
import spock.lang.Shared
import support.TestHub
import support.TestLocation
import support.ToolSpecBase

/**
 * Spec for the File Manager tools (libraries/mcp-files-lib.groovy):
 *
 * - toolListFiles  -> hub_list_files
 * - toolReadFile   -> hub_read_file
 * - toolWriteFile  -> hub_write_file   (Write master + confirm + 24h backup)
 * - toolDeleteFile -> hub_delete_file  (Write master + confirm + 24h backup)
 *
 * Mocking strategy (see docs/testing.md):
 *   - hubInternalGet                        -> HarnessSpec's hubGet.register(path); the
 *                                              /hub/fileManager/json stubs use the shape live
 *                                              hubs send (see listing() below)
 *   - getHubFiles                           -> the root name and type lookups; listing() stubs
 *                                              it on script.metaClass with the same entries and
 *                                              records each call in hubFilesCalls
 *   - downloadHubFile / uploadHubFile /
 *     deleteHubFile                         -> stubbed per-test on script.metaClass. As on a live
 *                                              hub, downloadHubFile throws NoSuchFileException for
 *                                              a missing name and FileSystemException for a folder;
 *                                              deleteHubFile does not fail for a missing name or a
 *                                              folder
 *
 * hub_write_file + hub_delete_file are gated centrally by the Write master at the
 * executeTool chokepoint (enableWrite, default ON; only an explicit ==false blocks),
 * then call requireDestructiveConfirm(args.confirm) which requires confirm=true AND a
 * lastBackupTimestamp within 24h — see ToolDestructiveHubOpsSpec for the same
 * confirm+backup gate's dedicated tests on hub_reboot / hub_shutdown / hub_delete_device.
 * The Write-master gate tests here are explicit rather than shared so each tool's gate
 * regression is discoverable from its own spec.
 */
class ToolManageFilesSpec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    def setup() {
        sharedLocation.hub = new TestHub(localIP: '192.168.1.50')
        hubFilesCalls.clear()
    }

    // Entries as live hubs send them: string id, size and date; a folder has size "0" and no
    // date or backupIncluded.
    private static Map fileEntry(String name, long size = 1, long date = 1L, boolean backupIncluded = true) {
        return [id: name.hashCode().toString(), type: 'file', name: name, size: size.toString(), date: date.toString(),
                backupIncluded: backupIncluded]
    }

    private static Map dirEntry(String name) {
        return [id: name.hashCode().toString(), type: 'dir', name: name, size: '0']
    }

    // The /hub/fileManager/json answer as live hubs send it: path is null at the root and the
    // folder name in a folder, and excludedFiles is a count. A root listing also stubs getHubFiles.
    private void listing(List files, Map extra = [:], String folder = null) {
        hubGet.register(folder ? "/hub/fileManager/json?folder=${folder}".toString() : '/hub/fileManager/json') { params ->
            JsonOutput.toJson([backupSelection: [excludedFiles: 0], files: files, path: folder, freeSpace: 1006527975] + extra)
        }
        if (!folder) hubFiles { -> files }
    }

    // Shared, because where-block closures that call listing() run on the shared spec instance.
    @Shared private List hubFilesCalls = []

    // Live getHubFiles() answers FileManagerEntry objects, not maps: name, type, a String byte
    // count as size and String epoch milliseconds as date; a folder has size "0" and a null date.
    // entries is read on each call so a spec can change the files.
    private void hubFiles(Closure entries) {
        script.metaClass.getHubFiles = { ->
            hubFilesCalls << 'getHubFiles'
            entries().collect { new Expando(name: it.name, type: it.type, size: it.size, date: it.date) }
        }
    }

    private void hubFilesFail(String message = 'down') {
        script.metaClass.getHubFiles = { ->
            hubFilesCalls << 'getHubFiles'
            throw new RuntimeException(message)
        }
    }

    private static java.nio.file.NoSuchFileException noSuchFile(String name) {
        return new java.nio.file.NoSuchFileException(name)
    }

    private static java.nio.file.FileSystemException fileSystemError(String name) {
        return new java.nio.file.FileSystemException(name, null, 'Exception occured while reading file')
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches HarnessSpec's fixed now()
    }

    // -------- toolListFiles --------

    def "hub_list_files returns the parsed JSON file list from /hub/fileManager/json"() {
        given:
        listing([fileEntry('b.csv', 200, 1794555886617L), fileEntry('a.txt', 100, 1794555880000L, false), dirEntry('webcore')],
                [freeSpace: 52428800, backupSelection: [excludedFiles: 1]])

        when:
        def result = script.toolListFiles()

        then: 'sorted alphabetically by name, with numeric size and lastModified'
        result.total == 3
        result.files*.name == ['a.txt', 'b.csv', 'webcore']
        result.files[0] == [name: 'a.txt', type: 'file', size: 100L, lastModified: 1794555880000L, backupIncluded: false]
        result.files[1].size instanceof Number
        result.files[1].lastModified instanceof Number

        and: 'a folder carries no size or date'
        result.files[2] == [name: 'webcore', type: 'dir']

        and: 'one download base instead of a URL per file, and no boilerplate'
        result.downloadUrlBase == 'http://192.168.1.50/local/'
        result.files.every { !it.containsKey('directDownload') }
        !result.containsKey('storage')
        result.freeSpaceBytes == 52428800L
        result.filesExcludedFromFullBackup == 1
    }

    def "hub_list_files converts a string size and date to numbers"() {
        given:
        listing([fileEntry('a.txt', 100450, 1794555886617L)])

        when:
        def result = script.toolListFiles()

        then:
        result.files[0].size == 100450L
        result.files[0].lastModified == 1794555886617L
    }

    def "hub_list_files lists a folder through the folder query and prefixes its download base"() {
        given:
        listing([fileEntry('piston.json', 10)], [:], 'webcore')

        when:
        def result = script.toolListFiles([folder: 'webcore'])

        then:
        result.folder == 'webcore'
        result.files*.name == ['piston.json']
        result.downloadUrlBase == 'http://192.168.1.50/local/webcore/'
    }

    def "hub_list_files falls back to the <HUB_IP> placeholder only when the hub IP is unknown"() {
        given:
        sharedLocation.hub = new TestHub()
        listing([fileEntry('a.txt')])

        expect:
        script.toolListFiles().downloadUrlBase == 'http://<HUB_IP>/local/'
    }

    def "hub_list_files filters file names by case-insensitive substring"() {
        given:
        listing([fileEntry('alpha.txt', 10), fileEntry('ALPINE.csv', 20), fileEntry('beta.txt', 30)])

        when:
        def result = script.toolListFiles([filter: 'AlP'])

        then:
        result.total == 2
        result.files*.name == ['ALPINE.csv', 'alpha.txt']
    }

    def "hub_list_files refuses a non-string filter before any hub read"() {
        when:
        script.toolListFiles([filter: 123])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('filter must be a string')
        hubGet.calls.isEmpty()
    }

    def "hub_list_files case folding is locale-independent"() {
        given:
        def prior = Locale.default
        Locale.default = new Locale('tr', 'TR')
        listing([fileEntry('TITLE.txt', 10), fileEntry('other.txt', 20)])

        when:
        def result = script.toolListFiles([filter: 'title'])

        then:
        result.files*.name == ['TITLE.txt']

        cleanup:
        Locale.default = prior
    }

    @spock.lang.Unroll
    def "hub_list_files filter survives the dispatch envelope in both gateway modes (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        listing([fileEntry('alpha.txt', 10), fileEntry('ALPINE.csv', 20), fileEntry('beta.txt', 30)])

        when:
        def response = mcpDriver.callTool('hub_list_files', [filter: 'AlP'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.total == 2
        inner.files*.name == ['ALPINE.csv', 'alpha.txt']

        where:
        useGateways << [true, false]
    }

    def "hub_list_files filters BEFORE paginating so every page holds only matches"() {
        // Ordering proof: the cursor must index into the FILTERED list. If pagination ran
        // first, total would count the non-matching files and they would surface on page 2.
        given:
        def names = (0..101).collect { fileEntry(String.format('match-%03d.txt', it)) }
        names << fileEntry('other-a.txt')
        names << fileEntry('other-b.txt')
        listing(names)

        when: 'first page of the filtered set'
        def page1 = script.toolListFiles([filter: 'MATCH', cursor: '0'])

        then: 'a full page of matches, with a cursor for the remainder'
        page1.total == 102
        page1.files.size() == 100
        page1.nextCursor == '100'

        when: 'the remainder'
        def page2 = script.toolListFiles([filter: 'MATCH', cursor: page1.nextCursor])

        then: 'the two pages together are exactly the 102 matches, no non-matching file anywhere'
        page2.files.size() == 2
        page2.nextCursor == null
        (page1.files*.name + page2.files*.name) == (0..101).collect { String.format('match-%03d.txt', it) }
    }

    @spock.lang.Unroll
    def "hub_list_files via dispatch returns sorted file list (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        listing([fileEntry('b.csv', 200, 1794555886617L), fileEntry('a.txt', 100, 1794555880000L)])

        when:
        def response = mcpDriver.callTool('hub_list_files', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.total == 2
        inner.files[0] == [name: 'a.txt', type: 'file', size: 100, lastModified: 1794555880000L, backupIncluded: true]
        inner.files[1].name == 'b.csv'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_files returns success:false when the listing #why"() {
        given:
        hubGet.register('/hub/fileManager/json', responder)

        when:
        def result = script.toolListFiles()

        then: 'a runtime failure, and no other endpoint is tried'
        result.success == false
        result.error.startsWith('Could not list File Manager')
        result.note.contains('Nothing was changed')
        hubGet.calls*.path == ['/hub/fileManager/json']

        where:
        why                    | responder
        'throws'               | { params -> throw new RuntimeException('Connection refused') }
        'is empty'             | { params -> null }
        'is an HTML page'      | { params -> '<html><body><a href="/local/foo.txt">foo.txt</a></body></html>' }
        'has no files list'    | { params -> JsonOutput.toJson('just a string') }
    }

    // -------- toolReadFile --------

    def "hub_read_file throws when fileName is missing"() {
        when:
        script.toolReadFile([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fileName is required')
    }

    @spock.lang.Unroll
    def "hub_read_file via dispatch maps missing-fileName IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_read_file', [:])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('fileName is required')

        where:
        useGateways << [true, false]
    }

    def "hub_read_file returns full content when it fits in one chunk"() {
        given:
        script.metaClass.downloadHubFile = { String name ->
            name == 'notes.txt' ? 'Hello, world!'.getBytes('UTF-8') : null
        }

        when:
        def result = script.toolReadFile([fileName: 'notes.txt'])

        then:
        result.success == true
        result.fileName == 'notes.txt'
        result.content == 'Hello, world!'
        result.totalLength == 13
        result.offset == 0
        result.chunkLength == 13
        result.hasMore == false
        result.directDownload.contains('/local/notes.txt')
    }

    @spock.lang.Unroll
    def "hub_read_file via dispatch returns full content envelope when it fits in one chunk (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        script.metaClass.downloadHubFile = { String name ->
            name == 'notes.txt' ? 'Hello, world!'.getBytes('UTF-8') : null
        }

        when:
        def response = mcpDriver.callTool('hub_read_file', [fileName: 'notes.txt'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.fileName == 'notes.txt'
        inner.content == 'Hello, world!'
        inner.totalLength == 13
        inner.hasMore == false

        where:
        useGateways << [true, false]
    }

    def "hub_read_file returns a chunk + nextOffset hint when content exceeds max chunk"() {
        given:
        def big = 'x' * 70000  // exceeds the 60000 max chunk
        script.metaClass.downloadHubFile = { String name -> big.getBytes('UTF-8') }

        when:
        def result = script.toolReadFile([fileName: 'big.txt'])

        then:
        result.chunkLength == 30000
        result.totalLength == 70000
        result.hasMore == true
        result.nextOffset == 30000
        result.remainingChars == 40000
        result.hint.contains('offset: 30000')
    }

    def "hub_read_file honours an explicit offset + length"() {
        given:
        script.metaClass.downloadHubFile = { String name -> '0123456789'.getBytes('UTF-8') }

        when:
        def result = script.toolReadFile([fileName: 'nums.txt', offset: 2, length: 4])

        then:
        result.content == '2345'
        result.offset == 2
        result.chunkLength == 4
        result.hasMore == true
        result.nextOffset == 6
    }

    def "hub_read_file never splits a surrogate pair between chunks (offset #offset, length #length)"() {
        given: 'the emoji is one character held as two UTF-16 units, at 3 and 4'
        script.metaClass.downloadHubFile = { String name -> 'abc\uD83D\uDE00de'.getBytes('UTF-8') }

        when:
        def result = script.toolReadFile([fileName: 'emoji.txt', offset: offset, length: length])

        then:
        result.success == true
        result.content == content
        result.offset == start
        result.chunkLength == content.length()
        result.nextOffset == next
        result.hasMore == (next != null)
        result.remainingChars == (next == null ? null : 7 - next)
        next == null || result.hint.contains("offset: ${next} ")
        result.totalLength == 7

        where:
        offset | length || start | content               | next
        0      | 3      || 0     | 'abc'                 | 3
        0      | 4      || 0     | 'abc\uD83D\uDE00'     | 5
        3      | 1      || 3     | '\uD83D\uDE00'        | 5
        4      | 1      || 5     | ''                    | 5
        4      | 2      || 5     | 'd'                   | 6
        50     | 1      || 50    | ''                    | null
        5      | 10     || 5     | 'de'                  | null
    }

    def "hub_read_file has no further chunk once an emoji that ends the file is returned whole"() {
        given:
        script.metaClass.downloadHubFile = { String name -> 'ab\uD83D\uDE00'.getBytes('UTF-8') }

        when:
        def result = script.toolReadFile([fileName: 'emoji.txt', offset: 0, length: 3])

        then:
        result.content == 'ab\uD83D\uDE00'
        result.hasMore == false
        !result.containsKey('nextOffset')
    }

    def "stepping #step through a file of emoji by a fixed length of #length reads it back exactly"() {
        given:
        String text = 'a' + '\uD83D\uDE00' * 20 + 'b'
        script.metaClass.downloadHubFile = { String name -> text.getBytes('UTF-8') }

        when:
        String joined = ''
        Integer at = 0
        while (at != null) {
            def chunk = script.toolReadFile([fileName: 'emoji.txt', offset: at, length: length])
            assert new String(chunk.content.getBytes('UTF-8'), 'UTF-8') == chunk.content
            joined += chunk.content
            at = step == 'by nextOffset' ? chunk.nextOffset : (chunk.hasMore ? at + length : null)
        }

        then:
        joined == text

        where:
        step             | length
        'by nextOffset'  | 3
        'by nextOffset'  | 1
        'by length'      | 3
        'by length'      | 4
    }

    def "hub_read_file says a missing file does not exist, with no listing"() {
        given: 'the hub throws NoSuchFileException for a missing file; a listing would fail'
        script.metaClass.downloadHubFile = { String name -> throw noSuchFile(name) }
        hubFilesFail()

        when:
        def result = script.toolReadFile([fileName: 'missing.txt'])

        then:
        result.success == false
        result.error == "File 'missing.txt' does not exist in File Manager."
        result.note.contains('hub_list_files')
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        result.note.count('hub_get_tool_guide') == 1
        hubFilesCalls.isEmpty()
        hubGet.calls.isEmpty()
    }

    def "hub_read_file still reports an unlisted name as missing when its download fails another way"() {
        given:
        script.metaClass.downloadHubFile = { String name -> throw fileSystemError(name) }
        listing([fileEntry('other.txt')])

        when:
        def result = script.toolReadFile([fileName: 'missing.txt'])

        then:
        result.error == "File 'missing.txt' does not exist in File Manager."
        hubFilesCalls == ['getHubFiles']
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "hub_read_file keeps the generic error when #why"() {
        given:
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException('read timed out') }
        setupListing()

        when:
        def result = script.toolReadFile([fileName: 'notes.txt'])

        then:
        result.success == false
        result.error == "File 'notes.txt' could not be read: read timed out"
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        result.directDownload == 'http://192.168.1.50/local/notes.txt'

        where:
        why                           | setupListing
        'the file is listed'          | { -> listing([fileEntry('notes.txt')]) }
        'the listing fails too'       | { -> hubFilesFail() }
    }

    @spock.lang.Unroll
    def "hub_read_file refuses #args before reading the file"() {
        given:
        script.metaClass.downloadHubFile = { String name -> throw new AssertionError('must not read') }

        when:
        script.toolReadFile([fileName: 'notes.txt'] + args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(message)

        where:
        args              | message
        [offset: -1]      | 'offset must be an integer from 0 to'
        [offset: 'abc']   | 'offset must be an integer from 0 to'
        [offset: 1.5]     | 'offset must be an integer from 0 to'
        [length: 1.5d]    | 'length must be an integer from 1 to 60000'
        [length: 3.0e5]   | 'length must be an integer from 1 to 60000'
        [length: 'x3.0']  | 'length must be an integer from 1 to 60000'
        [length: 0]       | 'length must be an integer from 1 to 60000'
        [length: 60001]   | 'length must be an integer from 1 to 60000'
        [offset: new BigDecimal('1E+1000000000')] | 'offset must be an integer from 0 to'
        [length: new BigDecimal('1E+400')]        | 'length must be an integer from 1 to 60000'
        [offset: new BigDecimal('1E-1000000000')] | 'offset must be an integer from 0 to'
    }

    @spock.lang.Unroll
    def "hub_read_file refuses a huge exponent #args without building the integer"() {
        given:
        script.metaClass.downloadHubFile = { String name -> throw new AssertionError('must not read') }

        when:
        script.toolReadFile([fileName: 'notes.txt'] + args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == message

        where:
        args                                      | message
        [offset: new BigDecimal('1E+1000000000')] | 'offset must be an integer from 0 to 2147483647; got 1E+1000000000.'
        [length: new BigDecimal('1E+400')]        | 'length must be an integer from 1 to 60000; got 1E+400.'
        [offset: new BigDecimal('1E-1000000000')] | 'offset must be an integer from 0 to 2147483647; got 1E-1000000000.'
    }

    @spock.lang.Unroll
    def "hub_read_file accepts a whole number sent as #args"() {
        given:
        script.metaClass.downloadHubFile = { String name -> '0123456789'.getBytes('UTF-8') }

        when:
        def result = script.toolReadFile([fileName: 'nums.txt'] + args)

        then:
        result.content == expected

        where:
        args                             | expected
        [length: 3.0]                    | '012'
        [length: 3.0d]                   | '012'
        [offset: 1.0, length: '3']       | '123'
        [offset: 0.0, length: 3.000]     | '012'
    }

    def "hub_read_file accepts the largest chunk and an offset past the end"() {
        given:
        script.metaClass.downloadHubFile = { String name -> '0123456789'.getBytes('UTF-8') }

        expect:
        script.toolReadFile([fileName: 'nums.txt', length: 60000]).content == '0123456789'
        script.toolReadFile([fileName: 'nums.txt', offset: 50]).with { content == '' && !hasMore }
    }

    // -------- toolWriteFile (DESTRUCTIVE: Write master + confirm + 24h backup) --------

    def "hub_write_file throws when confirm is not provided"() {
        given:
        enableWrite()

        when:
        script.toolWriteFile([fileName: 'x.txt', content: 'hi'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        ex.message.contains('confirm=true')
    }

    def "hub_write_file throws when the Write master is disabled"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_write_file', [fileName: 'x.txt', content: 'hi', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    def "hub_write_file throws when no recent backup exists"() {
        given:
        settingsMap.enableWrite = true
        // stateMap.lastBackupTimestamp is unset

        when:
        script.toolWriteFile([fileName: 'x.txt', content: 'hi', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
    }

    def "hub_write_file throws when fileName is missing"() {
        given:
        enableWrite()

        when:
        script.toolWriteFile([content: 'hi', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fileName is required')
    }

    def "hub_write_file throws when content is missing"() {
        given:
        enableWrite()

        when:
        script.toolWriteFile([fileName: 'x.txt', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('content is required')
    }

    @spock.lang.Unroll
    def "hub_write_file refuses non-string content #label before any read or write"() {
        given:
        enableWrite()
        def touched = []
        script.metaClass.downloadHubFile = { String name -> touched << "download:${name}"; null }
        script.metaClass.uploadHubFile = { String name, byte[] content -> touched << "upload:${name}" }

        when:
        script.toolWriteFile([fileName: 't.json', content: value, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "content must be a string (serialize JSON yourself before writing); got: ${rendered}".toString()
        touched.isEmpty()

        where:
        label    | value              || rendered
        'object' | [a: 1, b: [2, 3]]  || '[a:1, b:[2, 3]] (object)'
        'list'   | [1, 2]             || '[1, 2] (list)'
        'number' | 42                 || '42 (number)'
        'bool'   | true               || 'true (boolean)'
    }

    def "hub_write_file rejects invalid file names"() {
        given:
        enableWrite()

        when:
        script.toolWriteFile([fileName: badName, content: 'ok', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Invalid file name')

        where:
        badName         | _
        '.hidden'       | _   // the hub's upload fails on a leading period
        'with space'    | _
        'foo$bar'       | _   // $ isn't in the allowed [A-Za-z0-9._-] set
        'notes+1.txt'   | _   // the hub's upload refuses '+'
        'notes(1).txt'  | _   // and parentheses
        'café.txt'      | _   // non-ASCII rejected — ASCII-only allowlist
    }

    @spock.lang.Unroll
    def "#tool accepts a name starting with '#first', which the hub's upload accepts"() {
        given:
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> 'body'.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([fileEntry(fileName)])

        when:
        def result = script."${method}"([fileName: fileName, content: 'new', confirm: true])

        then:
        result.success == true
        result.fileName == fileName
        (tool == 'hub_delete_file') == (deleted == [fileName])

        where:
        tool              | method           | fileName      | first
        'hub_read_file'   | 'toolReadFile'   | '_under.txt'  | '_'
        'hub_read_file'   | 'toolReadFile'   | '-dash.txt'   | '-'
        'hub_delete_file' | 'toolDeleteFile' | '_under.txt'  | '_'
        'hub_delete_file' | 'toolDeleteFile' | '-dash.txt'   | '-'
        'hub_write_file'  | 'toolWriteFile'  | '_under.txt'  | '_'
        'hub_write_file'  | 'toolWriteFile'  | '-dash.txt'   | '-'
    }

    @spock.lang.Unroll
    def "#tool refuses a subfolder path before any hub call (#fileName)"() {
        given:
        enableWrite()
        script.metaClass.downloadHubFile = { String name -> throw new AssertionError('must not download') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('must not upload') }
        script.metaClass.deleteHubFile = { String name -> throw new AssertionError('must not delete') }

        when:
        script."${method}"([fileName: fileName, content: 'x', confirm: true])

        then: 'the refusal names only the calling tool; read and delete point at the folder listing only for a folder the hub can list'
        def e = thrown(IllegalArgumentException)
        e.message == message
        hubGet.calls.isEmpty()

        where:
        tool              | method           | fileName           || message
        'hub_read_file'   | 'toolReadFile'   | 'webcore/x.js'     || "'webcore/x.js' names a file in a subfolder; hub_read_file acts on root files only. List the folder with hub_list_files(folder: 'webcore'); its files download from that listing's downloadUrlBase."
        'hub_read_file'   | 'toolReadFile'   | 'webcore/a/x.js'   || "'webcore/a/x.js' names a file in a subfolder; hub_read_file acts on root files only. List the folder with hub_list_files(folder: 'webcore/a'); its files download from that listing's downloadUrlBase."
        'hub_delete_file' | 'toolDeleteFile' | 'webcore/x.js'     || "'webcore/x.js' names a file in a subfolder; hub_delete_file acts on root files only. List the folder with hub_list_files(folder: 'webcore'); its files download from that listing's downloadUrlBase."
        'hub_write_file'  | 'toolWriteFile'  | 'webcore/x.js'     || "'webcore/x.js' names a file in a subfolder. hub_write_file writes root files only; it cannot write into a subfolder."
        'hub_write_file'  | 'toolWriteFile'  | '../escape'        || "'../escape' names a file in a subfolder. hub_write_file writes root files only; it cannot write into a subfolder."
        'hub_read_file'   | 'toolReadFile'   | 'my.dir/x.txt'     || "'my.dir/x.txt' names a file in a subfolder; hub_read_file acts on root files only."
        'hub_delete_file' | 'toolDeleteFile' | 'my.dir/x.txt'     || "'my.dir/x.txt' names a file in a subfolder; hub_delete_file acts on root files only."
        'hub_read_file'   | 'toolReadFile'   | '../escape'        || "'../escape' names a file in a subfolder; hub_read_file acts on root files only."
        'hub_delete_file' | 'toolDeleteFile' | '/x.txt'           || "'/x.txt' names a file in a subfolder; hub_delete_file acts on root files only."
    }

    @spock.lang.Unroll
    def "#tool refuses a name the hub cannot hold before any hub call"() {
        given:
        enableWrite()
        script.metaClass.downloadHubFile = { String name -> throw new AssertionError('must not download') }
        script.metaClass.deleteHubFile = { String name -> throw new AssertionError('must not delete') }

        when:
        script."${method}"([fileName: 'my file.txt', confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('Invalid file name')
        hubGet.calls.isEmpty()

        where:
        tool              | method
        'hub_read_file'   | 'toolReadFile'
        'hub_delete_file' | 'toolDeleteFile'
    }

    @spock.lang.Unroll
    def "#tool reports a folder name as a folder and changes nothing"() {
        given:
        enableWrite()
        def changes = []
        script.metaClass.downloadHubFile = { String name -> throw fileSystemError(name) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> changes << "upload ${name}" }
        script.metaClass.deleteHubFile = { String name -> changes << "delete ${name}" }
        listing([fileEntry('a.txt'), dirEntry(folder)])

        when:
        def result = script."${method}"([fileName: folder, content: 'x', confirm: true])

        then:
        result.success == false
        result.fileName == folder
        result.error == "'${folder}' is a folder, not a file.".toString()
        result.note == "List it with hub_list_files(folder: '${folder}'). See hub_get_tool_guide(section='file_manager').".toString()
        changes.isEmpty()

        where:
        tool              | method           | folder
        'hub_read_file'   | 'toolReadFile'   | 'webcore'
        'hub_write_file'  | 'toolWriteFile'  | 'webcore'
        'hub_delete_file' | 'toolDeleteFile' | 'webcore'
        'hub_delete_file' | 'toolDeleteFile' | 'old_backup_20260419-100000'   // named as a backup, so found to be a folder from the listing, not a failed download
    }

    def "hub_write_file creates a new file when none exists"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> null }  // no existing file
        listing([fileEntry('other.txt')])
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << [name: name, content: new String(content, 'UTF-8')]
        }

        when:
        def result = script.toolWriteFile([fileName: 'new.txt', content: 'hello', confirm: true])

        then:
        result.success == true
        result.message.contains("'new.txt' created")
        result.fileName == 'new.txt'
        result.contentLength == 5
        result.backupFile == null
        uploads.size() == 1
        uploads[0].name == 'new.txt'
        uploads[0].content == 'hello'
    }

    @spock.lang.Unroll
    def "hub_write_file via dispatch creates a new file (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> null }
        listing([])
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << [name: name, content: new String(content, 'UTF-8')]
        }

        when:
        def response = mcpDriver.callTool('hub_write_file', [fileName: 'new.txt', content: 'hello', confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.message.contains("'new.txt' created")
        inner.fileName == 'new.txt'
        inner.contentLength == 5
        inner.backupFile == null
        uploads.size() == 1
        uploads[0].name == 'new.txt'
        uploads[0].content == 'hello'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_write_file via dispatch maps confirm-missing IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_write_file', [fileName: 'x.txt', content: 'hi'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('SAFETY CHECK FAILED')
        mcpDriver.parseInner(response).error.contains('confirm=true')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_write_file via dispatch refuses object content as a validation error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> null }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }

        when:
        def response = mcpDriver.callTool('hub_write_file', [fileName: 't.json', content: [a: 1, b: [2, 3]], confirm: true])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('content must be a string (serialize JSON yourself before writing); got: ')
        uploads.isEmpty()

        where:
        useGateways << [true, false]
    }

    def "hub_write_file backs up an existing file before overwriting"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name ->
            name == 'notes.txt' ? 'old content'.getBytes('UTF-8') : null
        }
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << [name: name, content: new String(content, 'UTF-8')]
        }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new content', confirm: true])

        then: 'backup upload preceded the write, and both land on the hub'
        uploads.size() == 2
        uploads[0].name.startsWith('notes_backup_')
        uploads[0].name.endsWith('.txt')
        uploads[0].content == 'old content'
        uploads[1].name == 'notes.txt'
        uploads[1].content == 'new content'

        and: 'response surfaces the backup name + download URL'
        result.success == true
        result.backupFile.startsWith('notes_backup_')
        result.backupDownload.contains('/local/notes_backup_')
        result.message.contains('updated')
    }

    def "hub_write_file skips the backup when the existing content equals the incoming content (retry-safe)"() {
        // The idempotentHint contract: a retry after a dropped response must not
        // mint another timestamped backup of the very bytes being written.
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name ->
            name == 'notes.txt' ? 'same content'.getBytes('UTF-8') : null
        }
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << [name: name, content: new String(content, 'UTF-8')]
        }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'same content', confirm: true])

        then: 'nothing is uploaded -- neither a backup copy nor the same bytes again'
        uploads.isEmpty()
        result.success == true
        result.unchanged == true
        result.message.contains('nothing was written')
        !result.backupFile
    }

    @spock.lang.Unroll
    def "hub_write_file identical content reaches the client as unchanged (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        script.metaClass.downloadHubFile = { String name -> 'same content'.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('must not upload') }

        when:
        def response = mcpDriver.callTool('hub_write_file', [fileName: 'notes.txt', content: 'same content', confirm: true])

        then:
        response.error == null
        !response.result.isError
        mcpDriver.parseInner(response).unchanged == true

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_write_file whose download throws writes nothing when #why"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException('File Manager API transient error') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        setupListing()

        when:
        def result = script.toolWriteFile([fileName: 'x.txt', content: 'hi', confirm: true])

        then: 'a file whose content could not be copied first is never overwritten'
        uploads.isEmpty()
        result.success == false
        result.fileName == 'x.txt'
        result.error == "Could not read the current 'x.txt' to take its backup copy (File Manager API transient error); nothing was written."
        result.note.count('File Manager API transient error') == 0
        result.note.contains(noteNeedle)
        result.note.contains('Retry once the read recovers, write the content under a new name, or save the current content from directDownload, then upload the new content over the file in Settings > File Manager.')
        !result.note.contains('download the current file from directDownload first')
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        result.note.count('hub_get_tool_guide') == 1
        result.directDownload == 'http://192.168.1.50/local/x.txt'

        where:
        why                         | setupListing                                                                                       | noteNeedle
        'the file is listed'        | { -> listing([fileEntry('x.txt')]) }                                                               | "'x.txt' exists but its content could not be downloaded."
        'the listing fails too'     | { -> hubFilesFail() }                                                                              | 'whether \'x.txt\' exists is unknown'
    }

    def "hub_write_file names the exception type when the failed download has no message"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> throw new IllegalStateException() }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        listing([fileEntry('x.txt')])

        when:
        def result = script.toolWriteFile([fileName: 'x.txt', content: 'hi', confirm: true])

        then:
        uploads.isEmpty()
        result.success == false
        result.error == "Could not read the current 'x.txt' to take its backup copy (IllegalStateException); nothing was written."
        !result.error.contains('null')
    }

    def "hub_write_file whose download throws creates the file when the listing lacks the name"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException(name) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        listing([fileEntry('other.txt'), dirEntry('webcore')])

        when:
        def result = script.toolWriteFile([fileName: 'x.txt', content: 'hi', confirm: true])

        then: 'one upload (the write itself), no backup copy of a file that does not exist'
        uploads == ['x.txt']
        result.success == true
        result.message == "File 'x.txt' created."
        result.backupFile == null
    }

    def "hub_write_file creates a name the download reports missing, with no listing, even when a listing would fail"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> throw noSuchFile(name) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        hubFilesFail()

        when:
        def result = script.toolWriteFile([fileName: 'x.txt', content: 'hi', confirm: true])

        then:
        uploads == ['x.txt']
        result.success == true
        result.message == "File 'x.txt' created."
        result.backupFile == null
        hubFilesCalls.isEmpty()
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "hub_write_file via dispatch creates a file whose download throws only when it is unlisted (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException(name) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        listing([fileEntry('other.txt')])

        when:
        def response = mcpDriver.callTool('hub_write_file', [fileName: 'x.txt', content: 'hi', confirm: true])

        then:
        response.error == null
        !response.result.isError
        mcpDriver.parseInner(response).message == "File 'x.txt' created."
        uploads == ['x.txt']

        where:
        useGateways << [true, false]
    }

    def "hub_write_file reports failure without throwing when uploadHubFile errors"() {
        given: 'no existing file — so the only upload attempt is the new-file write itself'
        enableWrite()
        def uploadCalls = []
        script.metaClass.downloadHubFile = { String name -> null }
        listing([])
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploadCalls << name
            throw new RuntimeException('hub storage full')
        }

        when:
        def result = script.toolWriteFile([fileName: 'x.txt', content: 'hi', confirm: true])

        then: 'exactly one upload attempt (the write itself) — no spurious backup attempt for a nonexistent file'
        uploadCalls == ['x.txt']
        result.success == false
        result.fileName == 'x.txt'
        result.error.contains('hub storage full')
        result.note == "The hub reported the upload failed; check with hub_list_files whether 'x.txt' now exists before retrying. See hub_get_tool_guide(section='file_manager')."
    }

    def "a write whose upload fails after the backup copy names that copy in its note"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            if (name == 'notes.txt') throw new RuntimeException('write refused')
            files[name] = content
        }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new content', confirm: true])

        then:
        result.success == false
        result.note ==~ /Its previous content is kept in the backup copy 'notes_backup_\d{8}-\d{6}-\d{3}\.txt'\. .*/
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
    }

    // -------- toolDeleteFile (DESTRUCTIVE: Write master + confirm + 24h backup) --------

    def "hub_delete_file throws when confirm is not provided"() {
        given:
        enableWrite()

        when:
        script.toolDeleteFile([fileName: 'x.txt'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        ex.message.contains('confirm=true')
    }

    def "hub_delete_file throws when the Write master is disabled"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_delete_file', [fileName: 'x.txt', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    def "hub_delete_file throws when fileName is missing"() {
        given:
        enableWrite()

        when:
        script.toolDeleteFile([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fileName is required')
    }

    // A listing that reflects uploads and deletes, seeded with six copies of notes.txt older than
    // the harness clock (2009), in the second-only name form, and
    // look-alike names that must never be pruned (another base name, another extension, no timestamp).
    private Map fileManagerWithOldCopies() {
        Map files = [:]
        (1..6).each { files["notes_backup_20080101-00000${it}.txt".toString()] = 'old'.getBytes('UTF-8') }
        ['notes-2_backup_20080101-000000.txt', 'notes_backup_20080101-000000.json', 'notes_backup_old.txt',
         'xnotes_backup_20080101-000000.txt'].each { files[it] = 'other'.getBytes('UTF-8') }
        files['notes.txt'] = 'current'.getBytes('UTF-8')
        hubFiles { -> files.keySet().collect { fileEntry(it, 3) } }
        script.metaClass.downloadHubFile = { String name -> files[name] }
        script.metaClass.uploadHubFile = { String name, byte[] content -> files[name] = content }
        script.metaClass.deleteHubFile = { String name -> files.remove(name) }
        return files
    }

    def "hub_write_file keeps the newest five backup copies of that file name only"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new content', confirm: true])

        then: 'the new copy plus the four newest older copies remain; the two oldest are removed'
        result.success == true
        result.removedOldBackups == ['notes_backup_20080101-000002.txt', 'notes_backup_20080101-000001.txt']
        result.backupRetention == 'copies'
        result.backupRetentionNote.contains('newest 5 backup copies')
        result.backupFile ==~ /notes_backup_\d{8}-\d{6}-\d{3}\.txt/
        !result.containsKey('pruneWarning')
        files.keySet().findAll { it ==~ /notes_backup_\d{8}-\d{6}(-\d{3})?\.txt/ }.size() == 5
        files.containsKey(result.backupFile)

        and: 'look-alike names are untouched'
        ['notes-2_backup_20080101-000000.txt', 'notes_backup_20080101-000000.json', 'notes_backup_old.txt',
         'xnotes_backup_20080101-000000.txt'].every { files.containsKey(it) }
    }

    def "hub_delete_file applies the same five-copy cap to its pre-delete copy"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()

        when:
        def result = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then:
        result.success == true
        !files.containsKey('notes.txt')
        result.removedOldBackups == ['notes_backup_20080101-000002.txt', 'notes_backup_20080101-000001.txt']
        result.backupRetention == 'copies'
        files.keySet().findAll { it ==~ /notes_backup_\d{8}-\d{6}(-\d{3})?\.txt/ }.size() == 5
    }

    def "hub_write_file still writes when the listing for pruning fails"() {
        given:
        enableWrite()
        hubFilesFail('listing unavailable')
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> name == 'notes.txt' ? 'old'.getBytes('UTF-8') : null }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new', confirm: true])

        then: 'the write lands and the response says the old copies were not checked'
        result.success == true
        !result.containsKey('removedOldBackups')
        result.pruneWarning.contains('listing failed')
        uploads.size() == 2
        uploads[1] == 'notes.txt'
    }

    def "hub_write_file writes nothing when the backup copy of an existing file fails"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> name == 'notes.txt' ? 'old'.getBytes('UTF-8') : null }
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << name
            if (name.contains('_backup_')) throw new RuntimeException('hub storage full')
        }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new', confirm: true])

        then:
        result.success == false
        result.fileName == 'notes.txt'
        result.error == "Could not back up existing 'notes.txt' before overwriting: hub storage full"
        result.note == "Nothing was written; 'notes.txt' still holds its previous content. Retry once File Manager accepts writes. See hub_get_tool_guide(section='file_manager')."
        uploads.size() == 1
        uploads[0].startsWith('notes_backup_')
    }

    def "a failed write prunes nothing, so every older copy survives"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            if (name == 'notes.txt') throw new RuntimeException('write refused')
            files[name] = content
        }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new content', confirm: true])

        then:
        result.success == false
        files.keySet().findAll { it ==~ /notes_backup_\d{8}-\d{6}(-\d{3})?\.txt/ }.size() == 7
    }

    def "a failed old-copy delete is reported as pruneWarning"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()
        script.metaClass.deleteHubFile = { String name ->
            if (name == 'notes_backup_20080101-000001.txt') throw new RuntimeException('busy')
            files.remove(name)
        }

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new content', confirm: true])

        then:
        result.success == true
        result.removedOldBackups == ['notes_backup_20080101-000002.txt']
        result.pruneWarning.contains('notes_backup_20080101-000001.txt')
    }

    def "two writes in the same second get distinct copy names, and both name forms are pruned by age"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()

        and: 'a clock that advances one millisecond per read, as two back-to-back writes see it'
        def clock = [1234567890000L]
        NOW_OVERRIDE.set({ -> clock[0]++ })

        when:
        def first = script.toolWriteFile([fileName: 'notes.txt', content: 'one', confirm: true])
        def second = script.toolWriteFile([fileName: 'notes.txt', content: 'two', confirm: true])

        then:
        first.backupFile != second.backupFile
        files.containsKey(first.backupFile) && files.containsKey(second.backupFile)
        def kept = files.keySet().findAll { it ==~ /notes_backup_\d{8}-\d{6}(-\d{3})?\.txt/ }
        kept.size() == 5
        // the newest three second-only copies stay beside the two millisecond copies
        kept.containsAll(['notes_backup_20080101-000004.txt', 'notes_backup_20080101-000005.txt', 'notes_backup_20080101-000006.txt'])
    }

    def "the copy just taken is never pruned, even when a clock step makes its name sort oldest"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()

        and: 'a clock that reads 2007 in any time zone (noon UTC, 1 Jan), before every existing 2008 copy'
        NOW_OVERRIDE.set({ -> 1167652800000L })

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: 'new content', confirm: true])

        then: 'the new copy survives and two old copies go instead, keeping five in all'
        result.success == true
        result.backupFile.startsWith('notes_backup_2007')
        files.containsKey(result.backupFile)
        result.removedOldBackups == ['notes_backup_20080101-000002.txt', 'notes_backup_20080101-000001.txt']
        files.keySet().findAll { it ==~ /notes_backup_\d{8}-\d{6}(-\d{3})?\.txt/ }.size() == 5
    }

    def "an existing file whose bytes differ is backed up even when its decoded text matches the incoming content"() {
        given:
        enableWrite()
        Map files = fileManagerWithOldCopies()
        byte[] invalidUtf8 = [-61] as byte[]   // a lone 0xC3 decodes to the replacement character
        files['notes.txt'] = invalidUtf8

        when:
        def result = script.toolWriteFile([fileName: 'notes.txt', content: '\uFFFD', confirm: true])

        then: 'the write is not treated as identical content, so the old bytes are copied first'
        result.success == true
        result.backupFile ==~ /notes_backup_\d{8}-\d{6}-\d{3}\.txt/
        files[result.backupFile] == invalidUtf8
    }

    def "hub_delete_file backs up then deletes a normal file"() {
        given:
        enableWrite()
        def uploads = []
        def deleted = []
        script.metaClass.downloadHubFile = { String name ->
            name == 'notes.txt' ? 'saved content'.getBytes('UTF-8') : null
        }
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << name
        }
        script.metaClass.deleteHubFile = { String name ->
            deleted << name
        }

        when:
        def result = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then: 'backup upload precedes the delete'
        uploads.size() == 1
        uploads[0].startsWith('notes_backup_')
        uploads[0].endsWith('.txt')
        deleted == ['notes.txt']

        and: 'result reports the backup and a recovery hint'
        result.success == true
        result.fileName == 'notes.txt'
        result.backupFile.startsWith('notes_backup_')
        result.backupDownload.contains('/local/notes_backup_')
        result.undoHint.contains('hub_read_file')
        result.undoHint.contains('nextOffset')
        result.undoHint.contains('backupDownload')
    }

    @spock.lang.Unroll
    def "hub_delete_file via dispatch backs up then deletes (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def uploads = []
        def deleted = []
        script.metaClass.downloadHubFile = { String name ->
            name == 'notes.txt' ? 'saved content'.getBytes('UTF-8') : null
        }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        script.metaClass.deleteHubFile = { String name -> deleted << name }

        when:
        def response = mcpDriver.callTool('hub_delete_file', [fileName: 'notes.txt', confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        uploads.size() == 1
        uploads[0].startsWith('notes_backup_')
        deleted == ['notes.txt']
        inner.success == true
        inner.fileName == 'notes.txt'
        inner.backupFile.startsWith('notes_backup_')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_delete_file via dispatch maps Write-master-disabled IAE to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = false

        when:
        def response = mcpDriver.callTool('hub_delete_file', [fileName: 'x.txt', confirm: true])

        then:
        response.error == null
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Write tools are disabled')

        where:
        useGateways << [true, false]
    }

    def "hub_delete_file skips auto-backup on files that are already backups (#fileName)"() {
        given: 'each name is one the server gives its own backups'
        enableWrite()
        def uploads = []
        def deleted = []
        listing([fileEntry(fileName)])
        script.metaClass.downloadHubFile = { String name -> 'ignored'.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        script.metaClass.deleteHubFile = { String name -> deleted << name }

        when:
        def result = script.toolDeleteFile([fileName: fileName, confirm: true])

        then: 'no backup-of-a-backup is written'
        uploads == []
        deleted == [fileName]
        result.success == true
        result.message.contains('Backup file')
        result.message.contains('deleted permanently')

        where:
        fileName                              | _
        'notes_backup_20260419-100000.txt'    | _   // a copy, as older versions named it
        'notes_backup_20260419-100000-123.txt' | _  // a copy
        'notes_backup_20260419-100000-123'    | _   // a copy of a file with no extension
        'site.tar_backup_20260419-100000-123.gz' | _ // a copy of a file with two dots
        'mcp_rule_backup_Porch_Light_20260419-100000.json' | _ // a deleted custom rule
        'mcp-backup-app-42.groovy'            | _   // app, driver or library source
        'mcp-backup-library-7-0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f.groovy' | _ // a second one of the same item
        'mcp-prerestore-driver-9.groovy'      | _   // the source a restore replaced
        'mcp-rm-backup-42-20260419-100000-123.json' | _ // a native rule
        'mcp-rm-backup-42-20260419-100000-123-0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f.json' | _
        'mcp-backup-index.json'               | _   // the backup index
        'mcp-backup-index.corrupt-20260419-100000.json' | _ // an unreadable index, set aside
    }

    def "hub_delete_file knows the name a rule snapshot is really saved under"() {
        given:
        enableWrite()
        def uploads = []
        def deleted = []
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        script.metaClass.downloadHubFile = { String name -> 'snapshot'.getBytes('UTF-8') }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        String saved = script._rmWriteRuleSnapshotLocked(42, 'spec', [ruleId: 42, timestamp: 1L]).fileName
        listing([fileEntry(saved)])

        when:
        def result = script.toolDeleteFile([fileName: saved, confirm: true])

        then: 'no copy of a copy'
        saved in uploads
        result.success == true
        !uploads.any { it.contains('_backup_') }
        deleted == [saved]
    }

    def "hub_delete_file takes a copy of a user's file whose name only looks like a backup (#fileName)"() {
        given:
        enableWrite()
        def uploads = []
        def deleted = []
        listing([fileEntry(fileName)])
        script.metaClass.downloadHubFile = { String name -> 'my notes'.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << [name: name, text: new String(content, 'UTF-8')] }
        script.metaClass.deleteHubFile = { String name -> deleted << name }

        when:
        def result = script.toolDeleteFile([fileName: fileName, confirm: true])

        then:
        result.success == true
        uploads.size() == 1
        uploads[0].name == result.backupFile
        uploads[0].text == 'my notes'
        deleted == [fileName]

        where:
        fileName << ['notes_backup_old.txt', 'my_backup_plan.txt', 'notes_backup_20260419.txt',
                     'notes_backup_20260419-100000-final.txt', 'notes_backup_20260419-100000.old.txt',
                     'mcp_rule_backup_notes.json', 'mcp-backup-notes.txt', 'mcp-backup-app-notes.groovy',
                     'mcp-rm-backup-notes.json', 'mcp-prerestore-notes.groovy']
    }

    def "hub_delete_file unlinks every manifest entry for the deleted backup file"() {
        given:
        enableWrite()
        backupIndex = [
            "rm-rule_42_old": [type: "rm-rule", ruleId: 42, fileName: "mcp-rm-backup-42-20260419-100000-123.json", timestamp: 1L],
            "rm-rule_42_alias": [type: "rm-rule", ruleId: 42, fileName: "mcp-rm-backup-42-20260419-100000-123.json", timestamp: 2L],
            "rm-rule_43_keep": [type: "rm-rule", ruleId: 43, fileName: "mcp-rm-backup-43-20260419-100000-123.json", timestamp: 3L]
        ]
        def deleted = []
        listing([fileEntry('mcp-rm-backup-42-20260419-100000-123.json')])
        script.metaClass.downloadHubFile = { String name -> throw new AssertionError("backup files must not be backed up again") }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError("backup files must not be uploaded again") }
        script.metaClass.deleteHubFile = { String name -> deleted << name }

        when:
        def result = script.toolDeleteFile([fileName: "mcp-rm-backup-42-20260419-100000-123.json", confirm: true])

        then:
        result.success == true
        result.message.contains("deleted permanently")
        !result.containsKey('warning')
        deleted == ["mcp-rm-backup-42-20260419-100000-123.json"]
        backupIndex.keySet() == ["rm-rule_43_keep"] as Set
    }

    def "hub_delete_file reports failure without throwing when deleteHubFile errors"() {
        given:
        enableWrite()
        script.metaClass.downloadHubFile = { String name -> 'bytes'.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> }
        script.metaClass.deleteHubFile = { String name ->
            throw new RuntimeException('permission denied')
        }

        when:
        def result = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then:
        result.success == false
        result.keySet() == ['success', 'fileName', 'error', 'note'] as Set
        result.fileName == 'notes.txt'
        result.error == "Failed to delete 'notes.txt': permission denied"
        result.note ==~ /Its backup copy 'notes_backup_.*' was taken first\. Check with hub_list_files whether 'notes\.txt' is still listed before retrying\. See hub_get_tool_guide\(section='file_manager'\)\./
    }

    @spock.lang.Unroll
    def "hub_delete_file failure reaches the client as error and note (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        script.metaClass.downloadHubFile = { String name -> 'bytes'.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> }
        script.metaClass.deleteHubFile = { String name -> throw new RuntimeException('permission denied') }

        when:
        def response = mcpDriver.callTool('hub_delete_file', [fileName: 'notes.txt', confirm: true])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.error == "Failed to delete 'notes.txt': permission denied"
        inner.note.contains('hub_list_files')
        !inner.containsKey('message')
        !inner.containsKey('suggestion')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_delete_file deletes nothing when #fileName does not exist"() {
        given:
        enableWrite()
        def deleted = []
        def uploads = []
        script.metaClass.downloadHubFile = { String name -> throw noSuchFile(name) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([fileEntry('other.txt')])

        when:
        def result = script.toolDeleteFile([fileName: fileName, confirm: true])

        then: 'a normal name is settled by its download; a backup-named one, which takes no download, by the listing'
        result.success == false
        result.error == "File '${fileName}' does not exist in File Manager; nothing was deleted."
        result.note.contains('hub_list_files')
        result.note.contains('An earlier call may already have deleted it') == retryHint
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        deleted.isEmpty()
        uploads.isEmpty()
        hubFilesCalls.size() == listings
        hubGet.calls.isEmpty()

        where:
        fileName                           | retryHint | listings
        'missing.txt'                      | true      | 0
        'notes_backup_20260419-100000.txt' | false     | 1
        'mcp-rm-backup-42-20260419-100000-123.json' | false     | 1
    }

    def "hub_delete_file still reports an unlisted name as missing when its download fails another way"() {
        given:
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw fileSystemError(name) }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([fileEntry('other.txt')])

        when:
        def result = script.toolDeleteFile([fileName: 'missing.txt', confirm: true])

        then:
        result.error == "File 'missing.txt' does not exist in File Manager; nothing was deleted."
        deleted.isEmpty()
        hubFilesCalls == ['getHubFiles']
    }

    def "a missing file's delete note points at its backup copies"() {
        given:
        enableWrite()
        script.metaClass.downloadHubFile = { String name -> throw noSuchFile(name) }

        expect:
        script.toolDeleteFile([fileName: 'notes.txt', confirm: true]).note ==
            "Use hub_list_files (filter narrows it) to find the exact file name. An earlier call may already have deleted it; its backup copy is listed by hub_list_files(filter: 'notes_backup_'). See hub_get_tool_guide(section='file_manager')."
    }

    def "hub_delete_file treats a null download of an unlisted file as missing"() {
        given:
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> null }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([])

        when:
        def result = script.toolDeleteFile([fileName: 'missing.txt', confirm: true])

        then:
        result.success == false
        deleted.isEmpty()
    }

    def "hub_delete_file still deletes a listed file it cannot download, with no backup copy and a warning"() {
        given: 'refusing would leave no way to remove a corrupt file'
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException('read timed out') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('no copy without content') }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([fileEntry('notes.txt')])

        when:
        def result = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then:
        result.success == true
        deleted == ['notes.txt']
        result.message == "File 'notes.txt' deleted. WARNING: Could not create backup before deletion."
        result.warning == 'The file contents could not be backed up before deletion. The data may be permanently lost.'
        !result.backupFile
    }

    def "hub_delete_file deletes nothing when the load limiter refused its backup download"() {
        given: 'the file is listed, so without the refusal check it would be deleted with no copy'
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException('App 1 generates excessive hub load') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('no copy without content') }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([fileEntry('notes.txt')])

        when:
        def result = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then: 'a temporary refusal is not treated as an unreadable file'
        result.success == false
        result.fileName == 'notes.txt'
        result.error == "Could not read 'notes.txt' to take its backup copy (App 1 generates excessive hub load); nothing was deleted."
        result.note.contains('Nothing was deleted')
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        deleted.isEmpty()
        hubFilesCalls.isEmpty()
    }

    @spock.lang.Unroll
    def "a delete the load limiter refused reaches the client as isError and deletes nothing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException('App 1 generates excessive hub load') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('no copy without content') }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        listing([fileEntry('notes.txt')])

        when:
        def response = mcpDriver.callTool('hub_delete_file', [fileName: 'notes.txt', confirm: true])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('excessive hub load')
        inner.error.contains('nothing was deleted')
        deleted.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_delete_file asks the hub to delete #fileName when the listing fails, without claiming it existed"() {
        given:
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw new RuntimeException('read timed out') }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('no copy without content') }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        hubFilesFail()

        when:
        def result = script.toolDeleteFile([fileName: fileName, confirm: true])

        then:
        result.success == true
        deleted == [fileName]
        result.message == "Could not check whether '${fileName}' exists: ${failed}. The hub was asked to delete it; it may not have existed.".toString()
        result.warning == warning
        !result.message.contains('deleted.')
        !result.warning.contains('lost')
        !result.backupFile

        where:
        fileName                           | failed                                                 | warning
        'notes.txt'                        | 'its download and the File Manager listing both failed' | "No backup copy was taken. Check with hub_list_files whether 'notes.txt' is still listed."
        'notes_backup_20260419-100000.txt' | 'the File Manager listing failed'                       | "Check with hub_list_files whether 'notes_backup_20260419-100000.txt' is still listed."
    }

    @spock.lang.Unroll
    def "#tool refusal '#needle' reaches the client as an isError result and changes nothing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def downloads = [], changes = []
        script.metaClass.downloadHubFile = { String name ->
            downloads << name
            throw name == 'missing.txt' ? noSuchFile(name) : fileSystemError(name)
        }
        script.metaClass.uploadHubFile = { String name, byte[] content -> changes << "upload ${name}" }
        script.metaClass.deleteHubFile = { String name -> changes << "delete ${name}" }
        if (listingFails) {
            hubGet.register('/hub/fileManager/json') { params -> throw new RuntimeException('Connection refused') }
            hubFilesFail('Connection refused')
        } else {
            listing([fileEntry('other.txt'), fileEntry('listed.txt'), dirEntry('webcore')])
        }

        when:
        def response = mcpDriver.callTool(tool, args)

        then:
        response.jsonrpc == '2.0'
        response.id == mcpDriver.lastSentId
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(needle)
        changes.isEmpty()
        downloads.size() == expectedDownloads

        and: 'a missing file is answered from its failed download, with no root listing'
        args.fileName != 'missing.txt' || (hubFilesCalls.isEmpty() && hubGet.calls.isEmpty())

        and: 'a subfolder path under a name that is not a listed folder gets no listing hint'
        !args.fileName?.toString()?.startsWith('my.dir/') || !mcpDriver.parseInner(response).error.contains('List the folder')

        where:
        [tool, args, listingFails, needle, expectedDownloads, useGateways] << [
            ['hub_list_files', [:], true, 'Could not list File Manager', 0],
            ['hub_read_file', [fileName: 'notes.txt', offset: -5], false, 'offset must be an integer from 0', 0],
            ['hub_read_file', [fileName: 'notes.txt', length: 70000], false, 'length must be an integer from 1 to 60000', 0],
            ['hub_read_file', [fileName: 'notes.txt', length: 'abc'], false, 'length must be an integer from 1 to 60000', 0],
            ['hub_read_file', [fileName: 'missing.txt'], false, "File 'missing.txt' does not exist in File Manager.", 1],
            ['hub_delete_file', [fileName: 'missing.txt', confirm: true], false, 'does not exist in File Manager; nothing was deleted', 1],
            ['hub_delete_file', [fileName: 'missing_backup_20260101-000000.txt', confirm: true], false, 'does not exist in File Manager; nothing was deleted', 0],
            ['hub_read_file', [fileName: 'webcore/x.js'], false, 'hub_read_file acts on root files only', 0],
            ['hub_delete_file', [fileName: 'webcore/x.js', confirm: true], false, 'hub_delete_file acts on root files only', 0],
            ['hub_write_file', [fileName: 'webcore/x.js', content: 'x', confirm: true], false, 'hub_write_file writes root files only', 0],
            ['hub_read_file', [fileName: 'my file.txt'], false, "Invalid file name 'my file.txt'", 0],
            ['hub_delete_file', [fileName: 'my file.txt', confirm: true], false, "Invalid file name 'my file.txt'", 0],
            ['hub_write_file', [fileName: 'my file.txt', content: 'x', confirm: true], false, "Invalid file name 'my file.txt'", 0],
            ['hub_read_file', [fileName: 'webcore'], false, "'webcore' is a folder, not a file.", 1],
            ['hub_write_file', [fileName: 'webcore', content: 'x', confirm: true], false, "'webcore' is a folder, not a file.", 1],
            ['hub_delete_file', [fileName: 'webcore', confirm: true], false, "'webcore' is a folder, not a file.", 1],
            ['hub_write_file', [fileName: 'listed.txt', content: 'x', confirm: true], false, "Could not read the current 'listed.txt' to take its backup copy (listed.txt: Exception occured while reading file); nothing was written.", 1],
            ['hub_write_file', [fileName: 'notes.txt', content: 'x', confirm: true], true, "Could not read the current 'notes.txt'", 1],
            ['hub_list_files', [folder: 'a b'], false, 'folder must be a relative File Manager folder path', 0],
            ['hub_list_files', [folder: 'a.b'], false, 'folder must be a relative File Manager folder path', 0],
            ['hub_read_file', [fileName: 'my.dir/x.txt'], false, "'my.dir/x.txt' names a file in a subfolder; hub_read_file acts on root files only.", 0],
            ['hub_delete_file', [fileName: 'my.dir/x.txt', confirm: true], false, "'my.dir/x.txt' names a file in a subfolder; hub_delete_file acts on root files only.", 0],
            ['hub_read_file', [fileName: 'notes.txt', length: 1.5], false, 'length must be an integer from 1 to 60000', 0],
            ['hub_read_file', [fileName: 'notes.txt', offset: new BigDecimal('1E+1000000000')], false, 'offset must be an integer from 0 to 2147483647; got 1E+1000000000.', 0],
        ].collectMany { row -> [true, false].collect { mode -> row + [mode] } }
    }

    def "a delete whose existence check fails is refused, deleting nothing, while the backup index is not loaded"() {
        given: 'the listing fails, the download fails, and the index cache is cold'
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw fileSystemError(name) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new AssertionError('no copy without content') }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        hubFilesFail()
        backupIndexStore.readError = new IllegalStateException('listing failed')

        when:
        def result = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then:
        result.success == false
        result.fileName == 'notes.txt'
        result.error.startsWith('Backup index unavailable')
        result.note.startsWith('Nothing was changed')
        result.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        deleted.isEmpty()
    }

    @spock.lang.Unroll
    def "a delete refused for an unloaded backup index reaches the client as isError (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def deleted = []
        script.metaClass.downloadHubFile = { String name -> throw fileSystemError(name) }
        script.metaClass.deleteHubFile = { String name -> deleted << name }
        hubFilesFail()
        backupIndexStore.readError = new IllegalStateException('listing failed')

        when:
        def response = mcpDriver.callTool('hub_delete_file', [fileName: 'notes.txt', confirm: true])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.fileName == 'notes.txt'
        inner.error.startsWith('Backup index unavailable')
        inner.note.startsWith('Nothing was changed')
        inner.note.endsWith("See hub_get_tool_guide(section='file_manager').")
        deleted.isEmpty()

        where:
        useGateways << [true, false]
    }

    def "an oversized hub_read_file result names a smaller length"() {
        expect:
        script._responseTooLargeSuggestion('hub_read_file') ==
            'This chunk is too large once JSON-escaped: quotes, backslashes, newlines and non-ASCII characters take several bytes each. Call again at the same offset with a smaller length, e.g. 10000.'
    }

    @spock.lang.Unroll
    def "a chunk of 30000 backslashes at length 60000 is too large once escaped, and the suggestion names length (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        script.metaClass.downloadHubFile = { String name -> ('\\' * 30000).getBytes('UTF-8') }

        when:
        def response = mcpDriver.callTool('hub_read_file', [fileName: 'slashes.txt', length: 60000])

        then:
        response.error == null
        def inner = mcpDriver.parseInner(response)
        inner.responseTooLarge == true
        inner.tool == 'hub_read_file'
        inner.suggestion == script._responseTooLargeSuggestion('hub_read_file')

        when: 'the same offset with a smaller length fits'
        def smaller = mcpDriver.parseInner(mcpDriver.callTool('hub_read_file', [fileName: 'slashes.txt', length: 10000]))

        then:
        smaller.success == true
        smaller.chunkLength == 10000
        smaller.nextOffset == 10000

        where:
        useGateways << [true, false]
    }

    def "write, read and delete results carry the hub's real download URL"() {
        given:
        enableWrite()
        Map files = ['notes.txt': 'old'.getBytes('UTF-8')]
        listing([fileEntry('notes.txt', 3, 1)])
        script.metaClass.downloadHubFile = { String name -> files[name] }
        script.metaClass.uploadHubFile = { String name, byte[] content -> files[name] = content }
        script.metaClass.deleteHubFile = { String name -> files.remove(name) }

        when:
        def write = script.toolWriteFile([fileName: 'notes.txt', content: 'new', confirm: true])
        def read = script.toolReadFile([fileName: 'notes.txt'])
        def delete = script.toolDeleteFile([fileName: 'notes.txt', confirm: true])

        then:
        write.directDownload == 'http://192.168.1.50/local/notes.txt'
        write.backupDownload == "http://192.168.1.50/local/${write.backupFile}".toString()
        read.directDownload == 'http://192.168.1.50/local/notes.txt'
        delete.backupDownload == "http://192.168.1.50/local/${delete.backupFile}".toString()
        [write, read, delete].every { !it.toString().contains('<HUB_IP>') }
    }
}
