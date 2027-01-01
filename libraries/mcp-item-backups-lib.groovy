library(name: "McpItemBackupsLib", namespace: "mcp", author: "kingpanther13", description: "Backup tool implementations for the MCP Rule Server: source-code backups (hub_list_backups/hub_get_backup/hub_restore_backup) AND whole-hub database backups (hub_create_backup/hub_delete_backup + the hub-DB scope of list/restore) -- issue #259 item #1. #include'd by the main app; gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// Start time of the last backup request the hub answered with a 5xx.
@groovy.transform.Field static volatile Long BACKUP_REFUSED_AT = null

def toolListItemBackups(args = null) {
    args = args ?: [:]
    // `scope` selects source backups, whole-hub database backups (issue #259 item #1) or both.
    def scope = (args.scope ?: "source").toString()
    if (!(scope in ["source", "hub_local", "hub_cloud", "hub", "all"])) {
        throw new IllegalArgumentException("scope must be one of: source, hub_local, hub_cloud, hub, all")
    }
    def hubSections = [:]
    if (scope in ["hub_local", "hub_cloud", "hub", "all"]) {
        def hb = _listHubBackups(scope in ["hub_local", "hub", "all"], scope in ["hub_cloud", "hub", "all"])
        if (hb.local != null) hubSections.hubLocalBackups = hb.local
        if (hb.cloud != null) hubSections.hubCloudBackups = hb.cloud
        if (hb.errors) { hubSections.hubBackupErrors = hb.errors; hubSections.partial = true }
        // Fold the automatic-backup schedule in alongside the hub-DB backups. A failed schedule
        // read joins the existing hubBackupErrors / partial path rather than failing the listing.
        def sched = _readHubBackupSchedule()
        // Network-share settings, which the hub serves only with full local backups (it answers
        // 403 without them; the UI reads them only then). Never a listing failure.
        if (sched.ok && sched.schedule?.hasFullLocalBackup == false) {
            hubSections.networkBackup = [available: false, note: "Network-share backups come with the Full Local Backup subscription, which this hub does not have."]
        } else {
            def netCfg = _readNetworkBackupSettings()
            hubSections.networkBackup = netCfg.ok ? netCfg.settings : [error: netCfg.error]
        }
        if (sched.ok) {
            hubSections.schedule = sched.schedule
        } else {
            hubSections.hubBackupErrors = (hubSections.hubBackupErrors ?: []) + [sched.error]
            hubSections.partial = true
        }
    }
    if (scope == "source") return _listSourceItemBackups(args)
    if (!(scope in ["source", "all"])) {
        return ([scope: scope] + hubSections + [note: "Whole-hub database backups. Restore via hub_restore_backup (scope=hub_local|hub_cloud); delete via hub_delete_backup."])
    }
    // scope == "all": source-code backups + the hub-DB sections in one response.
    return ([scope: scope] + _listSourceItemBackups(args) + hubSections)
}

private _listSourceItemBackups(args) {
    def manifest
    try { manifest = _itemBackupManifest() }
    catch (Exception e) {
        Map unavailable = _itemBackupIndexUnavailableResult(e)
        if (unavailable == null) throw e
        return unavailable + [backups: [], count: 0, total: 0]
    }

    if (manifest.isEmpty()) {
        return [
            backups: [],
            count: 0,
            total: 0,
            message: "No item backups exist yet. Backups are created automatically when you use hub_update_app, hub_update_driver, hub_update_library, or hub_delete_item, and before Rule Machine edits and deletes.",
            storageBudget: _itemBackupBudgetUsage(manifest),
            retentionPolicy: _itemBackupRetentionNote(),
            storage: "Backups are stored in the hub's File Manager (code as .groovy files, rules as .json). You can access them at http://<HUB_IP>/local/<filename> or via Hubitat > Settings > File Manager.",
            howToRestore: "Use 'hub_get_backup' to read a backup's source, then 'hub_restore_backup' to restore it (apps, drivers, libraries and rules). For a deleted app, driver or library, use 'hub_create_app', 'hub_create_driver' or 'hub_create_library' with the backup source."
        ]
    }

    def backupList = manifest.collect { key, entry ->
        def base = [
            backupKey: key,
            deletePending: entry.deletePending == true,
            type: entry.type,
            id: entry.id,
            fileName: entry.fileName,
            timestampEpoch: entry.timestamp ?: 0,
            timestamp: formatTimestamp(entry.timestamp),
            age: formatAge(entry.timestamp),
            sourceLength: entry.sourceLength ?: 0,
            sizeBytes: _itemBackupEntryBytes(entry),
            directDownload: "http://<HUB_IP>/local/${entry.fileName}"
        ]
        // App/driver/library entries carry version + sourceLength; rm-rule entries
        // carry reason + appLabel. Surface the right metadata per type so
        // the response stays informative without forcing callers to know
        // what missing fields mean.
        if (entry.type == "rm-rule") {
            base.ruleId = entry.ruleId
            base.appLabel = entry.appLabel
            base.reason = entry.reason
        } else {
            base.version = entry.version
        }
        return base
    }.sort { a, b -> (b.timestampEpoch <=> a.timestampEpoch) } // Newest first

    // Always paged: an unpaged listing of a full storage budget outgrows what the cloud relay delivers.
    def cursor = args?.cursor
    def paged = _paginateList(backupList, cursor ?: "", 50, "hub_list_backups")
    def result = [
        backups: paged.page,
        count: paged.page.size(),
        total: backupList.size(),
        storageBudget: _itemBackupBudgetUsage(manifest),
        retentionPolicy: _itemBackupRetentionNote(),
        storage: "Backup files are stored in the hub's local File Manager (Settings > File Manager). Files persist even if MCP is uninstalled.",
        howToRestore: "Use 'hub_restore_backup' with a backupKey to restore an app, driver, library or rule; create a deleted app, driver or library again with 'hub_create_app', 'hub_create_driver' or 'hub_create_library'. For a code backup (app, driver or library) you can instead download the .groovy file from File Manager and paste it into Apps Code / Drivers Code / Libraries code.",
        manualRestore: "Go to Hubitat > Settings > File Manager to see backup files. For a code backup (.groovy), download the file, then go to Apps Code (or Drivers Code, or FOR DEVELOPERS > Libraries code) > select the item > paste the source > click Save."
    ]
    if (backupList.any { it.deletePending }) {
        result.deletePendingNote = "Entries with deletePending=true record an incomplete deletion. If the file is still readable, hub_get_backup or hub_restore_backup can clear the marker and recover the backup. Recover promptly: the next backup publication purges unprotected pending entries and attempts to delete their files, even if still readable. Pending entries cannot be reused as baselines."
    }
    if (paged.nextCursor != null) {
        result.hasMore = true
        result.nextCursor = paged.nextCursor
        result.note = "Showing ${paged.page.size()} of ${backupList.size()} backups, newest first. Repeat the call with cursor '${paged.nextCursor}' for the next page.".toString()
    }
    return result
}

// A pending-deletion marker is written before the delete, so a delete that failed
// twice or a reload between the two leaves the marker on a file that still exists.
// Probe before refusing: a present file clears the marker and serves as a backup.
// Probe and clear run under the monitor against a fresh view, so a deletion that
// lands in between cannot be resurrected. Only the marker is committed: no
// retention trim and no file deletion ride on a read path.
private Map _healPendingItemBackup(String backupKey, Map entry) {
    return _withBackupLock("heal ${backupKey}") {
        Map manifest = _itemBackupManifest()
        Map current = manifest[backupKey]
        if (!(current instanceof Map) || current.fileName?.toString() != entry.fileName?.toString()) {
            return [success: false, error: "The indexed backup changed; refresh hub_list_backups and retry."]
        }
        byte[] bytes = null
        try { bytes = downloadHubFile(current.fileName.toString()) }
        catch (Exception probeErr) {
            mcpLog("warn", "hub-admin", "Could not probe '${current.fileName}' while resolving its pending-deletion marker: ${probeErr.message}")
            return [success: false, error: "File verification failed: ${probeErr.message}. Check File Manager and retry."]
        }
        if (bytes == null || bytes.length == 0) {
            return [success: false, error: "The file is missing or empty. Check File Manager or choose another backup."]
        }
        current.remove("deletePending")
        try { _commitItemBackupManifest(manifest) }
        catch (Exception commitError) {
            mcpLog("warn", "hub-admin", "Backup '${backupKey}' is readable but its pending-deletion marker could not be cleared: ${commitError.message}")
            return [success: false, error: "The file is readable, but its metadata could not be updated: ${commitError.message}. Retry recovery."]
        }
        mcpLog("warn", "hub-admin", "Backup '${backupKey}' was marked pending deletion but its file '${current.fileName}' is still present; the marker was cleared")
        return [success: true]
    }
}

def toolGetItemBackup(args) {
    if (!args.backupKey) throw new IllegalArgumentException("backupKey is required (e.g., 'app_123', 'driver_456', or 'library_42')")

    def manifest
    try { manifest = _itemBackupManifest() }
    catch (Exception e) {
        Map unavailable = _itemBackupIndexUnavailableResult(e)
        if (unavailable == null) throw e
        return unavailable + [backupKey: args.backupKey]
    }
    def entry = manifest.get(args.backupKey)

    if (!entry) {
        mcpLog("debug", "hub-admin", "Backup key '${args.backupKey}' not found in manifest")
        return [
            success: false,
            error: "No backup found for key '${args.backupKey}'",
            note: "Use 'hub_list_backups' to find the backupKey."
        ]
    }
    Map recovery = entry.deletePending == true ? _healPendingItemBackup(args.backupKey.toString(), entry) : [success: true]
    if (recovery.success != true) {
        return [
            success: false,
            error: "Backup '${args.backupKey}' is marked pending deletion and its file '${entry.fileName}' could not be recovered. ${recovery.error}",
            backupKey: args.backupKey,
            note: "Check File Manager and retry if the file is still present or the read failed temporarily. A readable file can recover this marker; otherwise choose a non-pending backup. Recover promptly: the next backup publication purges unprotected pending entries and attempts to delete their files, even if still readable."
        ]
    }

    def source
    try {
        def bytes = downloadHubFile(entry.fileName)
        if (bytes == null) throw new Exception("File not found in File Manager")
        source = new String(bytes, "UTF-8")
    } catch (Exception e) {
        mcpLogError("hub-admin", "Failed to read backup file '${entry.fileName}'", e)
        return [
            success: false,
            error: "Backup file '${entry.fileName}' could not be read: ${e.message}",
            backupKey: args.backupKey,
            note: "The file may have been deleted from File Manager. Check Hubitat > Settings > File Manager.",
            directDownload: "http://<HUB_IP>/local/${entry.fileName}"
        ]
    }

    def result = [
        backupKey: args.backupKey,
        type: entry.type,
        id: entry.id,
        fileName: entry.fileName,
        version: entry.version,
        timestamp: formatTimestamp(entry.timestamp),
        age: formatAge(entry.timestamp),
        sourceLength: source.length(),
        directDownload: "http://<HUB_IP>/local/${entry.fileName}"
    ]

    // Measured as sent: a rule snapshot is JSON, whose quotes grow when escaped.
    if (source.length() <= 60000) result.source = source
    if (!result.containsKey("source") || _toolResultEnvelopeBytes(result) > _responseSizeLimitBytes() - 2048) {
        result.remove("source")
        result.sourceTooLargeForResponse = true
        result.message = "Source code is ${source.length()} chars — too large for an MCP response. Download it directly from File Manager instead."
        result.manualDownload = "Go to http://<HUB_IP>/local/${entry.fileName} in your browser, or find it in Hubitat > Settings > File Manager."
    }

    if (entry.type == "app") {
        result.howToRestore = "To restore via MCP: call 'hub_restore_backup' with backupKey='${args.backupKey}' and confirm=true. To restore manually: download ${entry.fileName} from File Manager, go to Hubitat > Apps Code > app ID ${entry.id} > paste source > Save."
    } else if (entry.type == "rm-rule") {
        result.howToRestore = "To restore this rule snapshot via MCP: call 'hub_restore_backup' with backupKey='${args.backupKey}' and confirm=true. The restore reapplies the saved rule configuration."
    } else if (entry.type == "library") {
        result.howToRestore = "To restore via MCP: call 'hub_restore_backup' with backupKey='${args.backupKey}' and confirm=true. To restore manually: download ${entry.fileName} from File Manager, go to Hubitat > For Developers > Libraries Code > library ID ${entry.id} > paste source > Save."
    } else {
        result.howToRestore = "To restore via MCP: call 'hub_restore_backup' with backupKey='${args.backupKey}' and confirm=true. To restore manually: download ${entry.fileName} from File Manager, go to Hubitat > Drivers Code > driver ID ${entry.id} > paste source > Save."
    }

    return result
}

def toolRestoreItemBackup(args) {
    args = args ?: [:]
    // `scope` folds WHOLE-HUB database restore (issue #259 item #1) into this tool. hub_local/hub_cloud
    // REPLACE THE ENTIRE HUB DATABASE and REBOOT the hub -- far higher blast radius than a source
    // re-paste -- so they are confirm-gated here too. Default "source" = app/driver/library/rule restore.
    def scope = (args.scope ?: "source").toString()
    if (args.containsKey('sourceFile') && scope != 'source') throw new IllegalArgumentException('sourceFile is only for scope=source rule snapshot restoration')
    if (scope in ["hub_local", "hub_cloud"]) {
        requireDestructiveConfirm(args.confirm)
        return _restoreHubBackup(scope, args)
    }
    if (scope == "hub_uploaded") {
        requireDestructiveConfirm(args.confirm)
        return _restoreUploadedBackup(args)
    }
    if (scope != "source") {
        throw new IllegalArgumentException("scope must be 'source' (default), 'hub_local', 'hub_cloud', or 'hub_uploaded'.")
    }
    requireDestructiveConfirm(args.confirm)
    // read shallow: see _liveCodeForRestore
    try { return args.containsKey('sourceFile') ? _restoreRuleSnapshotFile(args) : _toolRestoreSourceBackup(args, _liveCodeForRestore(args.backupKey)) }
    catch (Exception e) {
        Map unavailable = _itemBackupIndexUnavailableResult(e)
        if (unavailable == null) throw e
        return unavailable + [backupKey: args.backupKey]
    }
}

private Map _toolRestoreSourceBackup(args, Map live) {
    if (!args.backupKey) throw new IllegalArgumentException("backupKey is required (e.g., 'app_123', 'driver_456', 'library_42', or 'rm-rule_<id>_<ts>')")

    def entry
    def source
    Map ruleSnapshot = null
    String preRestoreBackupKey = null
    String preRestoreFileName = null
    boolean undoAvailable = false
    String undoWarning = null
    Map heldUndo = null
    def currentVersion = null
    // Resolve the manifest entry, recover pending metadata, read its file, and write
    // the undo copy under the lock. The live source was read before the lock (see
    // _liveCodeForRestore); keep it there. Release before source saves or rule replay:
    // self-restore can recompile this app, and rule wizards can take minutes.
    Map earlyResult = _withBackupLock("restore ${args.backupKey}") {
        def manifest = _itemBackupManifest()
        entry = manifest.get(args.backupKey)

        if (!entry) {
            mcpLog("debug", "hub-admin", "Restore: backup key '${args.backupKey}' not found in manifest")
            return [
                success: false,
                error: "No backup found for key '${args.backupKey}'. Nothing was restored.",
                note: "Use 'hub_list_backups' to find the backupKey."
            ]
        }
        Map recovery = entry.deletePending == true ? _healPendingItemBackup(args.backupKey.toString(), entry) : [success: true]
        if (recovery.success != true) {
            return [
                success: false,
                error: "Backup '${args.backupKey}' is marked pending deletion and its file '${entry.fileName}' could not be recovered. ${recovery.error} Nothing was restored.",
                backupKey: args.backupKey,
                note: "Check File Manager and retry if the file is still present or the read failed temporarily. A readable file can recover this marker; otherwise choose a non-pending backup. Recover promptly: the next backup publication purges unprotected pending entries and attempts to delete their files, even if still readable."
            ]
        }

        // Rule snapshots restore through _rmRestoreFromBackup (native replay, import or settings
        // replay), not by posting source code.
        if (entry.type == "rm-rule") {
            try {
                ruleSnapshot = _rmReadBackupSnapshot(entry)
                return null
            } catch (Exception e) {
                mcpLogError("hub-admin", "RM rule restore failed for key ${args.backupKey}", e)
                return [success: false, error: e.message, backupKey: args.backupKey, type: "rm-rule"]
            }
        }

        // Read the backup source from File Manager
        try {
            def bytes = downloadHubFile(entry.fileName)
            if (bytes == null) throw new Exception("File not found in File Manager")
            source = new String(bytes, "UTF-8")
        } catch (Exception e) {
            mcpLogError("hub-admin", "Failed to read backup file '${entry.fileName}' for restore", e)
            return [
                success: false,
                error: "Backup file '${entry.fileName}' could not be read: ${e.message}",
                backupKey: args.backupKey,
                note: "The file may have been deleted from File Manager. Check Hubitat > Settings > File Manager."
            ]
        }

        if (!source) {
            mcpLog("warn", "hub-admin", "Backup file '${entry.fileName}' is empty -- cannot restore")
            return [
                success: false,
                error: "Backup file exists but is empty",
                backupKey: args.backupKey,
                note: "Nothing was restored. Choose another backup with hub_list_backups."
            ]
        }

        mcpLog("info", "hub-admin", "Restoring ${entry.type} ID ${entry.id} from backup file ${entry.fileName} (version ${entry.version}, ${formatTimestamp(entry.timestamp)})")

        // Retention must protect both the selected restore target and its verified undo.
        preRestoreBackupKey = "prerestore_${entry.type}_${entry.id}"
        // Undoing an undo must keep the selected key retryable if the save fails.
        if (preRestoreBackupKey == args.backupKey.toString()) preRestoreBackupKey += "_undo"
        try {
            String restoreSourceHash = _mrtrSha256(source)
            if (live.error != null) throw live.error
            Map parsed = live
            currentVersion = parsed.version
            if (parsed.source == source) {
                // A retry must not replace its original undo with already-restored
                // content. Missing undo is a warning when the source already matches.
                try {
                    def undo = _itemBackupManifest().get(preRestoreBackupKey)
                    if (!(undo instanceof Map) || undo.deletePending || undo.type != entry.type
                            || undo.id?.toString() != entry.id?.toString() || !undo.fileName
                            || undo.undoForBackupKey != args.backupKey.toString()
                            || undo.undoForSourceHash != restoreSourceHash || !undo.sourceHash) {
                        throw new IllegalStateException("Current source already matches this backup, but no matching pre-restore undo is recorded")
                    }
                    preRestoreFileName = undo.fileName.toString()
                    def undoBytes = downloadHubFile(preRestoreFileName)
                    if (undoBytes == null || _mrtrSha256(new String(undoBytes, "UTF-8")) != undo.sourceHash) {
                        throw new IllegalStateException("The recorded pre-restore undo file is missing or has changed")
                    }
                    undoAvailable = true
                    mcpLog("info", "hub-admin", "Current source already matches this backup -- preserving its verified pre-restore undo")
                } catch (Exception undoError) {
                    undoWarning = "No verified undo backup is available: ${undoError.message}. The live source already matches this backup; do not rely on an older pre-restore backup to undo it.".toString()
                    mcpLog("warn", "hub-admin", undoWarning)
                }
            } else {
                preRestoreFileName = _itemBackupFileName("mcp-prerestore-${entry.type}-${entry.id}.groovy")
                uploadHubFile(preRestoreFileName, parsed.source.getBytes("UTF-8"))
                String undoSourceHash = _mrtrSha256(parsed.source)
                try {
                    def undoBytes = downloadHubFile(preRestoreFileName)
                    if (undoBytes == null || _mrtrSha256(new String(undoBytes, "UTF-8")) != undoSourceHash) {
                        throw new IllegalStateException("Pre-restore backup upload could not be verified by reading the file back")
                    }
                    heldUndo = _holdEarlierUndo(preRestoreBackupKey, args.backupKey.toString(), undoSourceHash)
                } catch (Exception verificationError) {
                    try { deleteHubFile(preRestoreFileName) }
                    catch (Exception cleanupError) { mcpLog("error", "hub-admin", "Unverified undo file '${preRestoreFileName}' could not be removed: ${cleanupError.message}") }
                    throw verificationError
                }
                _publishUploadedItemBackup(preRestoreBackupKey, [
                    type: entry.type, id: entry.id, fileName: preRestoreFileName,
                    version: parsed.version, timestamp: now(), sourceLength: parsed.source.length(),
                    sizeBytes: parsed.source.getBytes("UTF-8").length,
                    undoForBackupKey: args.backupKey.toString(), undoForSourceHash: restoreSourceHash,
                    sourceHash: undoSourceHash
                ], [args.backupKey.toString(), heldUndo?.key])
                undoAvailable = true
                mcpLog("info", "hub-admin", "Pre-restore backup saved: ${preRestoreFileName} (version ${parsed.version}, ${parsed.source.length()} chars)")
            }
        } catch (Exception preBackupErr) {
            mcpLogError("hub-admin", "Pre-restore backup failed for ${entry.type} ${entry.id} (backupKey ${args.backupKey}); restore aborted", preBackupErr)
            return [
                success: false, undoAvailable: false,
                error: "Could not create pre-restore backup: ${preBackupErr.message}. Nothing was restored.",
                backupKey: args.backupKey,
                note: "The current source was left untouched, so nothing needs undoing. Confirm ${entry.type} ID ${entry.id} still exists and that File Manager accepts writes, then retry. To restore without an undo point, fetch the source with hub_get_backup and apply it with hub_update_app, hub_update_driver or hub_update_library (hub_create_app, hub_create_driver or hub_create_library if the ${entry.type} was deleted)."
            ]
        }

        return null
    }
    if (earlyResult != null) return earlyResult
    if (ruleSnapshot != null) {
        try {
            Map restored = _rmRestoreFromBackup(entry, ruleSnapshot, args?.preserveRuleId != false, args.backupKey?.toString())
            return restored.recreateButtonRule ? _rmRecreateButtonRule(ruleSnapshot, restored.recreateButtonRule, entry.fileName, args.backupKey.toString()) : restored
        }
        catch (Exception e) {
            mcpLogError("hub-admin", "RM rule restore failed for key ${args.backupKey}", e)
            return [success: false, error: e.message, backupKey: args.backupKey, type: "rm-rule"]
        }
    }

    // Restoring the MCP server's OWN code drops the response exactly like a self-update
    // (the recompile kills the in-flight request), so it gets the same empty-body leniency
    // and lastSelfDeploy stash the update path has. Computed before the try so the
    // exception path can stash too.
    boolean isSelfRestore = false
    if (entry.type == "app") {
        def selfIds = [app?.id?.toString(), _resolveSelfAppClassId()?.toString()].findAll { it != null }
        isSelfRestore = selfIds.contains(entry.id?.toString())
    }

    // Save straight to the hub, not through the update tools: their automatic pre-save backup takes
    // this item's key and would replace the backup being restored.
    try {
        // The version from the pre-lock live read is the optimistic lock for the save; id present => in-place update.
        def saveVersion = currentVersion ?: entry.version
        def savePath = "/${entry.type}/saveOrUpdateJson"
        def parsed = hubInternalPostJson(savePath, groovy.json.JsonOutput.toJson([id: entry.id as Integer, source: source, version: saveVersion]))

        def success = false
        def errorMsg = null
        def stale = _staleVersionRejection(parsed)
        if (stale != null) {
            errorMsg = "the ${entry.type} changed while restoring (version ${saveVersion} was read; the hub now has ${stale.currentVersion ?: 'a newer one'}): ${_hubMessageText(parsed.message ?: parsed.errorMessage)}. Nothing was restored; retry to restore over the current version."
        } else if (parsed instanceof Map) {
            success = parsed.success == true
            if (success && parsed.id != null && parsed.id.toString() != entry.id.toString()) {
                success = false
                errorMsg = "Hub reported success but saved to ${entry.type} id ${parsed.id} instead of the targeted id ${entry.id} -- a duplicate code entry may have been created."
            } else if (!success) {
                errorMsg = _hubMessageText(parsed.message ?: parsed.errorMessage) ?: "hub response lacked success=true: ${parsed.toString().take(200)}"
            }
        } else if (parsed == null) {
            // null is strictly an EMPTY body (non-JSON bodies arrive as the _unparseable sentinel
            // and fail above). Lenient only for a self-restore; otherwise fail closed.
            success = isSelfRestore
            if (!success) errorMsg = "Empty response from ${savePath} — restore may or may not have applied. Verify the ${entry.type} source before retrying."
        } else {
            errorMsg = "Unexpected response shape from ${savePath}: ${parsed.toString().take(200)}"
        }

        // Only a JSON refusal is definite: any other reply, or a save at another id, may have changed the code.
        boolean unconfirmed = !success && (!(parsed instanceof Map) || parsed._unparseable || parsed.success == true)
        if (isSelfRestore) _stashSelfRestore(success, success ? null : (errorMsg ?: "Restore failed -- the hub returned an error"), unconfirmed, source,
            success && parsed == null ? [assumed: true] + (currentVersion != null ? [status: "saving", startedVersion: currentVersion, appId: entry.id.toString()] : [:]) : [:])

        if (success) {
            // undoAvailable: this restore, or the unanswered one it retries, changed the source, so every kept copy is out of
            // date. Otherwise nothing changed, and a kept copy may be the only useful undo.
            if (undoAvailable) {
                _itemBackupManifest().findAll { it.key.startsWith("prerestore_${entry.type}_${entry.id}_") && it.key.contains("_earlier") && it.key != args.backupKey }
                    .each { _settleEarlierUndo([key: it.key, entry: it.value], "dropped") }
            }
            mcpLog("info", "hub-admin", "Restore succeeded: ${entry.type} ID ${entry.id} restored to version ${entry.version}")
            def restoreResult = [
                success: true,
                message: "Restored ${entry.type} ID ${entry.id} to version ${entry.version} (backup from ${formatTimestamp(entry.timestamp)})",
                type: entry.type,
                id: entry.id,
                restoredVersion: entry.version,
                undoAvailable: undoAvailable
            ]
            if (undoAvailable) {
                String undoNote = _itemBackupRetentionNote()
                restoreResult.preRestoreBackup = preRestoreBackupKey
                restoreResult.preRestoreFile = preRestoreFileName
                restoreResult.backupRetentionNote = undoNote
                restoreResult.undoHint = "To undo this restore, use 'hub_restore_backup' with backupKey='${preRestoreBackupKey}'. ${undoNote}"
            } else {
                restoreResult.warning = undoWarning
            }
            if (isSelfRestore && parsed == null) {
                restoreResult.assumed = true
                restoreResult.note = "This restored the MCP server's own code, so the hub's response was dropped by the recompile -- success is inferred, not hub-confirmed. Read hub_get_info.lastSelfDeploy until confirmedVersion appears, or read the source back with hub_get_source."
            }
            return restoreResult
        } else {
            mcpLog("error", "hub-admin", "Restore failed for ${entry.type} ID ${entry.id}: ${errorMsg ?: 'unknown error'}")
            return _restoreSaveFailed(entry, args.backupKey, errorMsg ?: 'unknown error', unconfirmed, undoAvailable ? preRestoreBackupKey : null, heldUndo)
        }
    } catch (Exception e) {
        mcpLogError("hub-admin", "Restore failed with exception for ${entry.type} ID ${entry.id}", e)
        Integer status = _httpStatusOf(e)
        boolean unconfirmed = status == null || status >= 500
        String hubError = _hubErrorMessage(e)
        if (isSelfRestore) _stashSelfRestore(false, "Restore failed: ${hubError}", unconfirmed, source, [:])
        return _restoreSaveFailed(entry, args.backupKey, hubError, unconfirmed, undoAvailable ? preRestoreBackupKey : null, heldUndo)
    }
}

// unconfirmed: no answer, a server error or an unreadable one, so the save may have landed.
// inferred: the assumed/saving fields when the hub answered with an empty body; hub_get_info settles that record later.
private void _stashSelfRestore(boolean success, error, boolean unconfirmed, source, Map inferred) {
    try {
        def stash = [success: success, error: unconfirmed ? "The save may have landed; read the source back with hub_get_source. ${error}" : error,
                     sourceMode: "restore", importUrl: null, sourceLength: (source != null ? source.length() : 0), at: now()] + inferred
        if (unconfirmed) stash.outcomeUnknown = true
        atomicState.lastSelfDeploy = stash
    } catch (Exception stashErr) {
        mcpLog("error", "hub-admin", "lastSelfDeploy stash write failed -- self-restore outcome record lost: ${stashErr}")
    }
}

// unconfirmed: the hub may have saved the source, so the result carries the undo copy made before the save, when there is one.
private Map _restoreSaveFailed(entry, backupKey, error, boolean unconfirmed, undoKey, Map heldUndo) {
    _settleEarlierUndo(heldUndo, unconfirmed ? "kept" : "putBack")
    def out = [success: false, error: "Restore failed: ${error}", backupKey: backupKey,
               note: "Check the live source and confirm this backup is still available with hub_get_backup before retrying or restoring manually.",
               directDownload: "http://<HUB_IP>/local/${entry.fileName}"]
    if (unconfirmed) {
        out.outcomeUnknown = true
        if (undoKey) {
            out.preRestoreBackup = undoKey
            out.note = "The source may have been restored. ${out.note} To put the previous source back, restore preRestoreBackup."
            if (heldUndo) out.note += " The undo copy of the restore before this one is kept as '${heldUndo.key}'."
        }
    }
    return out
}

// A new undo copy takes the key of the one an earlier restore made. That one stays under a second key until the
// save is answered, because a refused save replaces nothing and leaves it the only useful undo.
// Its size counts as 0 meanwhile, so holding it cannot evict another backup.
// An undo copy that already equals the live source is no use as an undo: when an unanswered restore kept an older
// one, hold that instead.
private Map _holdEarlierUndo(String undoKey, String backupKey, String liveHash) {
    return { wrapped ->
        def earlier = _itemBackupManifest().get(undoKey)
        String key = undoKey + "_earlier"
        if (key == backupKey) key += "_undo"
        if (earlier?.sourceHash == liveHash) earlier = _itemBackupManifest().get(key) ?: earlier
        if (!(earlier instanceof Map) || earlier.deletePending) return null
        // 0 is left by a call that never settled; null counts sourceLength instead
        if (!earlier.sizeBytes) earlier = earlier + [sizeBytes: null]
        _publishItemBackup(key, earlier + [sizeBytes: 0], [backupKey, undoKey])
        return [key: key, entry: earlier, undoKey: undoKey, backupKey: backupKey]
    }.call(null)
}

// action: dropped (the save landed), putBack (the hub refused it) or kept (unknown). Never changes the restore's result.
private _settleEarlierUndo(Map held, String action) {
    return { wrapped ->
        if (held == null) return null
        String file = held.entry.fileName
        try {
            if (action == "kept") {
                _publishItemBackup(held.key, held.entry, [held.backupKey, held.undoKey])
            } else if (action == "putBack") {
                _publishItemBackup(held.undoKey, held.entry, [held.backupKey, held.key])
                unlinkItemBackupManifestFile(file, held.key)
            } else {
                unlinkItemBackupManifestFile(file, held.key)
                if (!_itemBackupManifest().values().any { it.fileName == file }) deleteHubFile(file)
            }
        } catch (Exception e) {
            mcpLog("error", "hub-admin", "The earlier undo copy '${file}' could not be ${action == 'putBack' ? 'put back' : action}: ${e.message}. Check it in Settings > File Manager.")
        }
    }.call(null)
}

// The live code (source, version) a restore replaces, or [error: the exception that stopped the read]; empty for a
// rule or an unknown key. Called from toolRestoreItemBackup before the backup lock, so it runs with few
// frames on the stack: right after a library save the hub reloads this app, and the same read made
// deeper overflowed the small thread stack.
private Map _liveCodeForRestore(backupKey) {
    def target = backupKey ? _itemBackupManifest().get(backupKey) : null
    if (!target || target.type == "rm-rule") return [:]
    try {
        boolean lib = target.type == "library"
        def responseText = lib ? hubInternalGet("/library/list/single/data/${target.id}") : hubInternalGet("/${target.type}/ajax/code", [id: target.id])
        if (!responseText) throw new IllegalStateException("Current source fetch returned an empty response")
        def parsed = new groovy.json.JsonSlurper().parseText(responseText)
        if (lib) parsed = (parsed instanceof List && !parsed.isEmpty()) ? parsed[0] : null
        if (!(parsed instanceof Map) || !(parsed.source instanceof String) || !parsed.source) {
            throw new IllegalStateException("Current source fetch did not return source code")
        }
        return [source: parsed.source, version: parsed.version]
    } catch (Exception e) { return [error: e] }
}

private Map _restoreRuleSnapshotFile(Map args) {
    if (args.containsKey('backupKey')) throw new IllegalArgumentException('Choose sourceFile or backupKey, not both')
    if (!(args.sourceFile instanceof String) || !(args.sourceFile ==~ /^[A-Za-z0-9][A-Za-z0-9._-]*\.json$/)) {
        throw new IllegalArgumentException('sourceFile must be a JSON file name in File Manager, without a URL or directory path')
    }
    if (args.preserveRuleId == false) throw new IllegalArgumentException('sourceFile restores the existing original rule; preserveRuleId must be true or omitted')
    String fileName = args.sourceFile
    def indexed
    try { indexed = _itemBackupManifest().find { key, entry -> entry.fileName == fileName } }
    catch (Exception e) {
        // Nothing has been read or changed yet, so the caller gets the index's own structured result.
        Map unavailable = _itemBackupIndexUnavailableResult(e)
        if (unavailable == null) throw e
        return unavailable + [sourceFile: fileName]
    }
    try {
        if (indexed) throw new IllegalArgumentException("sourceFile must be a separate unindexed copy; use backupKey '${indexed.key}' for this saved backup".toString())
        Map snapshot = _rmReadBackupSnapshot([fileName: fileName])
        if (snapshot.captureFormat != 'native-rule-edit-v1') throw new IllegalArgumentException('sourceFile requires a complete native-rule-edit-v1 rule snapshot')
        // The native replay validates target identity and all referenced devices before capturing
        // undo or mutating. The supplied file is read once and never published into the backup index.
        return _rmRestoreNativeEdit(snapshot, null) + [sourceFile: fileName]
    } catch (Exception failure) {
        return [success: false, partial: false, type: 'rm-rule', sourceFile: fileName, error: failure.message?.toString()]
    }
}

// ==================== Hub-DB (whole-hub database) backup tools — issue #259 item #1 ====================
// These manage the WHOLE-HUB database backup (settings/devices/automations/state), a DIFFERENT domain
// from the source-code item backups above. Wire format reverse-engineered from resources/hub2-source
// (vue-hub2-backup-restore.min.js): list = GET /hub2/localBackups (array) and GET /hub2/cloudBackups?reload= ({backups:[]});
// restore = GET /hub2/restoreLocalBackup?fileName= and GET /hub2/restoreCloudBackup?fileName=<path>&restorePassword=<pwd>&t=<ms>
// (BOTH reboot the hub); delete = GET /hub2/deleteLocalBackup?fileName= and GET /hub2/deleteCloudBackup?path=;
// schedule = POST /hub2/updateBackupSchedule; cloud backup now = GET /hub/cloud/triggerBackupWithStatus?migration=false
// (answers when the upload ends). hub_uploaded and the full-restore paths multipart-upload the
// archive the way the browser does (_postMultipartBackup).

void _validateCreateBackupArgs(args) {
    // The argument and confirm checks a backup call needs, made before any hub call or write reservation.
    args = args ?: [:]
    _requireBooleanOptions(args, ["cloud", "full", "mock", "scheduleOnly", "testNetworkBackup"])
    if (args.mockEpoch != null) {
        if (args.mock != true) throw new IllegalArgumentException("mockEpoch applies only with mock=true.")
        if (!(args.mockEpoch.toString() ==~ /\d{1,18}/)) throw new IllegalArgumentException("mockEpoch must be a whole number of epoch milliseconds.")
    }
    String solo = args.cloud == true ? "cloud" : (args.cloudDownload != null ? "cloudDownload" : null)
    if (solo) {
        // An explicit false asks for nothing, so it may come along.
        def others = ["full", "cloudDownload", "mock", "scheduleOnly", "schedule", "networkBackup", "testNetworkBackup"].findAll { it != solo && args.get(it) != null && args.get(it) != false }
        if (others) throw new IllegalArgumentException("${solo} runs on its own; send ${others.join(', ')} on a separate call.")
        if (solo == "cloudDownload") _validateCloudDownloadArgs(args.cloudDownload)
        if (args.confirm != true) {
            throw new IllegalArgumentException(solo == "cloud" ? "cloud=true uploads a new backup to the Hubitat cloud: pass confirm=true." :
                                                                 "cloudDownload writes the backup to File Manager: pass confirm=true.")
        }
        return
    }
    if (args.mock == true && settings.enableDeveloperMode != true) {
        throw new IllegalArgumentException("hub_create_backup mock=true requires Developer Mode (it satisfies the destructive-confirm gate WITHOUT a real backup -- test environments only).")
    }
    if (args.schedule != null) _validateScheduleArgs(args.schedule)
    if (args.networkBackup != null) _validateNetworkBackupArgs(args.networkBackup)
    if (_backupCallCreates(args) && args.confirm != true) {
        throw new IllegalArgumentException("You must set confirm=true to create a backup (or pass scheduleOnly=true WITH schedule / networkBackup / testNetworkBackup to only change settings).")
    }
}

private boolean _backupCallCreates(Map args) {
    // Only scheduleOnly WITH a schedule / networkBackup / testNetworkBackup skips creating a backup.
    return !(args.scheduleOnly == true && (args.schedule != null || args.networkBackup != null || args.testNetworkBackup == true))
}

def toolCreateHubBackup(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        args = args ?: [:]
        _validateCreateBackupArgs(args)

        if (args.cloud == true) return _createCloudBackup()
        // cloudDownload copies an existing cloud backup into File Manager: its own mode, no backup made.
        if (args.cloudDownload != null) return _downloadCloudBackup(args.cloudDownload)
        def schedulePresent = args.schedule != null
        def networkPresent = args.networkBackup != null
        def testNetwork = args.testNetworkBackup == true
        // Settings ride along on the same call: a `schedule` object (/hub2/updateBackupSchedule) and the
        // network-share settings. Everything is validated before the first write, so a refused call
        // changes nothing.
        def willCreate = _backupCallCreates(args)
        if (willCreate && args.full == true && args.mock != true) {
            def unavailable = _fullBackupUnavailable()
            if (unavailable) return unavailable
        }
        def netCurrent = null
        if (networkPresent || testNetwork) {
            netCurrent = _readNetworkBackupSettings()
            if (!netCurrent.ok) {
                def out = [success: false, error: netCurrent.error, note: "Nothing was changed."]
                if (_readHubBackupSchedule().schedule?.hasFullLocalBackup == false) out.note = "Nothing was changed. Network-share backups come with the Full Local Backup subscription, which this hub does not have."
                return out
            }
            if (networkPresent) {
                def spec = args.networkBackup
                boolean enabled = spec.containsKey("enabled") ? spec.enabled == true : netCurrent.raw.enabled == true
                def path = spec.containsKey("networkPath") ? spec.networkPath : netCurrent.raw.networkPath
                if (enabled && !path) throw new IllegalArgumentException("networkBackup.enabled=true needs networkPath (e.g. //nas/backups); the hub has none stored.")
            }
        }

        def scheduleUpdated = false
        if (schedulePresent) {
            def sched = _setHubBackupSchedule(args.schedule)
            if (sched.success != true) {
                def out = [success: false, error: "Failed to update backup schedule: ${sched.error}", note: sched.note]
                if (sched.outcome) out.outcome = sched.outcome
                if (willCreate) out += [backupCreated: false, note: "No backup was created. ${sched.note}"]
                return out
            }
            scheduleUpdated = true
        }
        def networkResult = null
        if (networkPresent || testNetwork) {
            networkResult = _applyNetworkBackup(networkPresent ? args.networkBackup : null, testNetwork, netCurrent)
            if (networkResult.success != true) {
                // Say exactly what reached the hub: the schedule, the share settings, and no backup.
                def saved = []
                if (scheduleUpdated) saved << "the backup schedule"
                if (networkResult.settingsSaved == true) saved << "the network share settings"
                networkResult.scheduleUpdated = scheduleUpdated
                if (saved && !networkResult.outcome) networkResult.partial = true
                if (willCreate) networkResult.backupCreated = false
                networkResult.note = (saved ? "Saved: ${saved.join(' and ')}. " : networkResult.outcome ? "" : "Nothing was saved. ") +
                                     (willCreate ? "No backup was created. " : "") + (networkResult.note ?: "")
                return networkResult
            }
        }
        if (!willCreate) {
            def out = [success: true, scheduleUpdated: scheduleUpdated,
                       message: "Backup settings updated; no backup created (scheduleOnly=true).",
                       note: "Run hub_create_backup again without scheduleOnly to also create a backup now."]
            if (networkResult) out.networkBackup = networkResult.networkBackup
            return out
        }
        // The Write master is enforced centrally in executeTool; this tool creates the backup itself, so
        // it cannot require a pre-existing recent one (no requireDestructiveConfirm). Confirm for the
        // create path was already validated above (before any schedule write).
        def settingsDone = [scheduleUpdated: scheduleUpdated] + (networkResult ? [networkBackup: networkResult.networkBackup] : [:])
        boolean settingsSaved = scheduleUpdated || networkResult?.settingsSaved == true
        if (args.mock == true) {
            // Test-hub lever (maintainer-directed): stamp ONLY the destructive-confirm gate record
            // without performing any real backup -- the hub backup is a heavy operation the platform's
            // load limiter punishes, and e2e needs the GATED tools tested, not the backup itself.
            // Developer-mode-gated (_validateCreateBackupArgs) so a production client can't silently satisfy the gate with a lie.
            // mockEpoch stamps an arbitrary epoch (e.g. a deliberately STALE one) so e2e can drive
            // the gate's stale-stamp fallback path against the hub's real backup list.
            def backupTime = (args.mockEpoch != null) ? (args.mockEpoch as Long) : now()
            state.lastBackupTimestamp = backupTime
            mcpLog("warn", "hub-admin", "MOCK backup recorded (no real backup performed; developer mode)")
            return settingsDone + [
                success: true,
                mocked: true,
                message: "MOCK backup recorded: the destructive-confirm gate is satisfied but NO real backup was created.",
                backupTimestamp: formatTimestamp(backupTime),
                backupTimestampEpoch: backupTime,
                note: "Test environments only. Create a real backup before relying on restore."
            ]
        }

        mcpLog("info", "hub-admin", "Creating hub backup (async trigger; the backup file is never downloaded through this app)...")

        try {
            if (args.full == true) return _createFullLocalBackup(settingsDone, settingsSaved)
            // GET /hub/backupDB?fileName=latest makes the hub create a backup and stream the .lzf back.
            def waited = _awaitLocalBackup("database", [path: "/hub/backupDB", query: [fileName: "latest"], timeout: 300])
            boolean statusUnreadable = waited.unreadable == true

            if (!waited.confirmed) {
                // Do NOT satisfy the 24h destructive-confirm gate on an UNVERIFIED backup. Stamping
                // state.lastBackupTimestamp here would let destructive ops proceed believing a recovery
                // point exists when it may not (a rejected/in-progress/failed backup) -- a silent failure.
                // Leave the gate unstamped and report failure so the caller blocks until a backup is real.
                mcpLog("warn", "hub-admin", "Hub backup triggered but completion was NOT confirmed (${statusUnreadable ? 'statusJson was unreadable' : 'no completion signal within ' + waited.seconds + 's'}); destructive-confirm gate left unsatisfied")
                return settingsDone + [
                    success: false,
                    confirmed: false,
                    outcome: "unknown",
                    error: statusUnreadable
                        ? "Hub backup was triggered but completion could not be confirmed (/hub/backup/statusJson was unreadable)."
                        : "Hub backup was triggered but did not confirm complete within ${waited.seconds}s (no finished new entry in the hub's local backup list; it may still be running or have failed).",
                    note: "The 24h destructive-confirm gate was NOT satisfied -- do NOT run destructive ops yet. " +
                          "A large backup can still be completing; verify with hub_list_backups (scope=hub_local) or in the Hubitat UI (Settings -> Backup and Restore). " +
                          "Once the backup has finished, destructive tools accept it directly from the hub's backup list -- no re-run of hub_create_backup needed."
                ]
            }

            def backupTime = now()
            state.lastBackupTimestamp = backupTime
            mcpLog("info", "hub-admin", "Hub backup completed at ${formatTimestamp(backupTime)}")
            return settingsDone + [
                success: true,
                confirmed: true,
                message: "Hub backup created successfully",
                backupTimestamp: formatTimestamp(backupTime),
                backupTimestampEpoch: backupTime,
                note: "This backup is stored on the hub (Hubitat UI: Settings -> Backup and Restore)."
            ]
        } catch (Exception e) {
            mcpLogError("hub-admin", "Hub backup FAILED", e)
            return settingsDone + (settingsSaved ? [partial: true] : [:]) + [
                success: false,
                error: "Backup failed: ${e.message}",
                note: "The backup could not be created. Do not run destructive tools until a backup exists. " +
                      "Retry, or create a backup from the Hubitat web UI."
            ]
        }
    }.call(null)
}

// Why a full local backup cannot be made here, checked before anything is written (null when it can
// be, or when the hub's backup data is unreadable and the request is sent anyway).
private Map _fullBackupUnavailable() {
    def info = null
    try { info = _parseJsonOrNull(hubInternalGet("/hub2/backup/json")) }
    catch (Exception e) { mcpLog("warn", "hub-admin", "full backup pre-check: /hub2/backup/json unreadable (${e.message}); requesting the backup anyway") }
    if (!(info instanceof Map && info.hasFullLocalBackup == false)) return null
    return [success: false, full: true, scheduleUpdated: false, error: "This hub does not offer full local backups (hasFullLocalBackup is false).",
            note: "Full local backups need the Full Local Backup subscription (hub_get_info(includeSubscriptions=true)). Nothing was changed; hub_create_backup without full makes a database backup."]
}

// "Back up to the cloud now" from Settings > Backup and Restore. The hub answers once the upload ends.
// Nothing is stamped for the 24h destructive gate.
private Map _createCloudBackup() {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def info = null
        try { info = _parseJsonOrNull(hubInternalGet("/hub2/backup/json")) }
        catch (Exception e) { mcpLog("warn", "hub-admin", "cloud backup pre-check: /hub2/backup/json unreadable (${e.message}); requesting the backup anyway") }
        if (info instanceof Map && info.hasCloudBackupEntitlements == false) {
            return [success: false, cloud: true, error: "This hub has no cloud backup subscription (hasCloudBackupEntitlements is false).",
                    note: "Nothing was sent. hub_create_backup without cloud makes a local database backup."]
        }
        def r
        try {
            r = _parseJsonOrNull(hubInternalGet("/hub/cloud/triggerBackupWithStatus", [migration: false], 300))
        } catch (Exception e) {
            mcpLogError("hub-admin", "cloud backup request failed", e)
            Integer status = _httpStatusOf(e)
            if (status != null && status < 500) {
                return [success: false, cloud: true, error: "The hub refused the cloud backup: ${_hubErrorMessage(e)}", note: "Nothing was backed up to the cloud."]
            }
            return [success: false, cloud: true, outcome: "unknown",
                    error: "The cloud backup request ${status != null ? 'failed on the hub (HTTP ' + status + ')' : 'got no answer'}: ${_hubErrorMessage(e)}",
                    note: "The hub may still be uploading. Do not resend: check hub_list_backups(scope='hub_cloud') for a new entry first."]
        }
        if (!(r instanceof Map)) {
            mcpLog("warn", "hub-admin", "cloud backup: the hub's answer was not readable; the outcome is unknown")
            return [success: false, cloud: true, outcome: "unknown", error: "The hub's answer to the cloud backup was not readable.",
                    note: "Check hub_list_backups(scope='hub_cloud') for a new entry before retrying."]
        }
        def parts = ["database", "zigbee", "zwave", "fileManager", "upload"].findAll { r.containsKey(it) }.collectEntries { [(it): r.get(it) == true] }
        if (r.status == true) {
            def out = [success: true, cloud: true, message: (r.message ?: "Cloud backup completed.").toString(), parts: parts]
            if (r.degraded == true) {
                out.degraded = true
                out.message = "Cloud backup completed with a warning."
                out.warning = (r.message ?: "The hub reported the backup as degraded.").toString()
            }
            out.note = "It is listed by hub_list_backups(scope='hub_cloud'). This call does not update this app's 24h backup record for destructive tools."
            return out
        }
        def missing = [zigbee: "Zigbee backup", database: "database backup", zwave: "Z-Wave backup", fileManager: "file manager backup", upload: "backup upload"]
                .findAll { k, v -> r.get(k) == false }.values()
        String error = (r.message ?: (missing ? "Backup failed, incomplete tasks: ${missing.join(', ')}." : "The hub did not report success.")).toString()
        mcpLog("warn", "hub-admin", "cloud backup failed: ${error} (parts: ${parts})")
        return (parts.upload ? [partial: true] : [:]) + [success: false, cloud: true, parts: parts, error: error,
                note: parts.upload ? "The hub reports the upload as done: check hub_list_backups(scope='hub_cloud') for a new entry before retrying." :
                                     "Nothing was backed up to the cloud. Check the cloud backup subscription and the hub's internet connection (Settings > Backup and Restore), then retry."]
    }.call(null)
}

// asynchttpGet completion sink for the backup triggers (/hub/backupDB and /hub2/createFullLocalBackup):
// the archive body is never read into this app; the new entry in the hub's backup list confirms it.
def backupResponseSink(response, data) {
    // The async /hub/backupDB response is the one place a rejected backup request surfaces. It
    // can arrive after toolCreateHubBackup returns, so a finished new entry in the hub's backup list
    // confirms a backup, never this. A non-2xx is logged loudly, and a 5xx marks its request refused
    // for _awaitLocalBackup, which reads the mark for a full backup only: that refusal raises an alert.
    try {
        def st = response?.status
        if (st != null && !(st >= 200 && st < 300)) {
            mcpLog("error", "hub-admin", "Hub backup async request returned non-2xx status=${st}; the backup may have been rejected -- verify before relying on it")
            if (st >= 500 && data?.at != null) BACKUP_REFUSED_AT = data.at as Long
        } else {
            mcpLog("debug", "hub-admin", "backup async response status=${st}")
        }
    } catch (Exception ignored) { }
}

// POST /hub2/updateBackupSchedule {localBackupFrequency,cloudBackupFrequency,hour,minute,cloudBackupPassword}.
// Returns [success:true] or [success:false, error, note, outcome?]. Called by toolCreateHubBackup.
private _setHubBackupSchedule(Map schedule) {
    // READ-MERGE from GET /hub2/backup/json so omitted fields keep their current value -- the
    // POST is wholesale-shaped (it carries localBackupFrequency/cloudBackupFrequency/hour/minute),
    // so sending a partial set would blank the rest. Field names differ across the two endpoints:
    // read = databaseCleanupTimeHour/databaseCleanupJobMinute; write = hour/minute.
    def cur
    try {
        cur = _parseJsonOrNull(hubInternalGet("/hub2/backup/json"))
    } catch (Exception e) {
        mcpLogError("hub-admin", "could not read current backup schedule", e)
        return [success: false, error: "Could not read the current backup schedule (/hub2/backup/json): ${e.message}", note: "Nothing was changed."]
    }
    if (!(cur instanceof Map)) return [success: false, error: "The hub's current backup schedule is unreadable (/hub2/backup/json).", note: "Nothing was changed."]
    // The caller's fields were checked before any hub call (_validateScheduleArgs); this guards the hub's.
    Integer hour = _scheduleInt(schedule.containsKey("hour") ? schedule.hour : cur.databaseCleanupTimeHour)
    Integer minute = _scheduleInt(schedule.containsKey("minute") ? schedule.minute : cur.databaseCleanupJobMinute)
    if (hour == null || minute == null) {
        return [success: false, error: "The hub's current backup time is unreadable (/hub2/backup/json).", note: "Nothing was changed. Pass both hour and minute."]
    }
    def localFreq = schedule.containsKey("localBackupFrequency") ? _scheduleInt(schedule.localBackupFrequency) : cur.localBackupFrequency
    def cloudFreq = schedule.containsKey("cloudBackupFrequency") ? _scheduleInt(schedule.cloudBackupFrequency) : cur.cloudBackupFrequency
    // The save replaces the stored cloud password, so without a new one send back the one the hub returned,
    // as its own page does. Null means none is set, which the hub allows: the password is optional.
    String password = schedule.cloudBackupPassword ?: (cur.backupPassword ?: "")
    def body = [
        localBackupFrequency: localFreq,
        cloudBackupFrequency: cloudFreq,
        hour: hour,
        minute: minute,
        cloudBackupPassword: password
    ]
    try {
        def parsed = hubInternalPostJson("/hub2/updateBackupSchedule", groovy.json.JsonOutput.toJson(body))
        if (parsed instanceof Map && parsed.success == true) {
            return [success: true]
        }
        if (parsed instanceof Map && !parsed._unparseable) return [success: false, error: parsed.message ?: parsed.error ?: "hub reported failure", note: "Nothing was changed."]
        return [success: false, outcome: "unknown", error: "the hub's answer was not readable",
                note: "The schedule may have been saved. Read it with hub_list_backups(scope='hub_local') before retrying."]
    } catch (Exception e) {
        mcpLogError("hub-admin", "updateBackupSchedule failed", e)
        Integer status = _httpStatusOf(e)
        if (status != null && status < 500) return [success: false, error: _hubErrorMessage(e), note: "Nothing was changed."]
        return [success: false, outcome: "unknown", error: "the save was not confirmed: ${_hubErrorMessage(e)}",
                note: "The schedule may have been saved. Read it with hub_list_backups(scope='hub_local') before retrying."]
    }
}

// A whole number from a JSON number or a digit string; null for anything else.
private Integer _scheduleInt(v) {
    if (v instanceof Number) {
        BigDecimal d = v as BigDecimal
        return (d.stripTrailingZeros().scale() <= 0 && d.abs() < 1000000000) ? (d as Integer) : null
    }
    return (v instanceof String && v ==~ /\d{1,9}/) ? (v as Integer) : null
}

private void _validateScheduleArgs(spec) {
    def known = ["hour", "minute", "localBackupFrequency", "cloudBackupFrequency", "cloudBackupPassword"]
    if (!(spec instanceof Map) || spec.isEmpty()) throw new IllegalArgumentException("schedule must be an object with at least one of ${known.join(', ')}.")
    def unknown = spec.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown schedule field(s): ${unknown.join(', ')}. Valid: ${known.join(', ')}.")
    Map ranges = [hour: 23, minute: 59]
    ranges.each { k, max ->
        if (!spec.containsKey(k)) return
        Integer v = _scheduleInt(spec.get(k))
        if (v == null || v < 0 || v > max) throw new IllegalArgumentException("schedule.${k} must be a whole number 0-${max}, got: ${spec.get(k)}")
    }
    def freqs = [0, 1, 2, 3, 5, 7, 14, 21, 28]
    ["localBackupFrequency", "cloudBackupFrequency"].each { k ->
        if (spec.containsKey(k) && !(_scheduleInt(spec.get(k)) in freqs)) {
            throw new IllegalArgumentException("schedule.${k} must be one of ${freqs.join(', ')} (days; 0 = off), got: ${spec.get(k)}")
        }
    }
    if (spec.cloudBackupPassword != null && !(spec.cloudBackupPassword instanceof String)) throw new IllegalArgumentException("schedule.cloudBackupPassword must be a string.")
    if (spec.cloudBackupPassword != null && !spec.cloudBackupPassword.trim()) {
        throw new IllegalArgumentException("schedule.cloudBackupPassword is blank. Omit it to keep the stored password; remove a password in Settings > Backup and Restore.")
    }
}

private void _validateCloudDownloadArgs(spec) {
    def known = ["path", "cloudBackupPassword", "part"]
    if (!(spec instanceof Map)) throw new IllegalArgumentException("cloudDownload must be an object: {path, cloudBackupPassword?, part?}.")
    def unknown = spec.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown cloudDownload field(s): ${unknown.join(', ')}. Valid: ${known.join(', ')}.")
    if (!spec.path) {
        throw new IllegalArgumentException("cloudDownload needs a path from hub_list_backups(scope='hub_cloud'); cloudBackupPassword and part ('database' or 'files') are optional.")
    }
    def notText = ["path", "cloudBackupPassword"].findAll { spec.get(it) != null && !(spec.get(it) instanceof String) }
    if (notText) throw new IllegalArgumentException("cloudDownload ${notText.join(', ')} must be a string.")
    if (spec.part != null && !(spec.part.toString() in ["database", "files"])) throw new IllegalArgumentException("cloudDownload.part must be 'database' or 'files'.")
}

private Map _readHubBackupSchedule() {
    // Read the current automatic-backup schedule from GET /hub2/backup/json -- the same source
    // _setHubBackupSchedule read-merges before a write. Field names differ from the write endpoint
    // (read = databaseCleanupTimeHour/databaseCleanupJobMinute; write = hour/minute). The cloud-backup
    // password (backupPassword) is deliberately NEVER returned -- it is a secret. Returns [ok:true, schedule:[...]] on success, or [ok:false, error:...] when
    // the read OR a non-numeric frequency/time field fails -- so hub_list_backups can fold the schedule
    // into the hub-DB listing (and route the failure through its existing hubBackupErrors/partial path)
    // instead of failing the whole call.
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def cur
        try {
            def raw = hubInternalGet("/hub2/backup/json")
            def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
            if (!(parsed instanceof Map)) {
                return [ok: false, error: "schedule: the hub did not return a readable backup schedule (/hub2/backup/json)"]
            }
            cur = parsed
        } catch (Exception e) {
            mcpLogError("hub-admin", "could not read current backup schedule", e)
            return [ok: false, error: "schedule: could not read the backup schedule (/hub2/backup/json): ${e.message}"]
        }
        // Convert the numeric fields inside the error-handled path: a non-numeric value from the hub must
        // surface as ok:false (-> hubBackupErrors/partial), never throw out and abort the whole listing.
        try {
            Integer localFreq = (cur.localBackupFrequency != null) ? (cur.localBackupFrequency as Integer) : null
            Integer cloudFreq = (cur.cloudBackupFrequency != null) ? (cur.cloudBackupFrequency as Integer) : null
            return [ok: true, schedule: [
                localBackupFrequency: localFreq,
                cloudBackupFrequency: cloudFreq,
                hour: (cur.databaseCleanupTimeHour != null) ? (cur.databaseCleanupTimeHour as Integer) : null,
                minute: (cur.databaseCleanupJobMinute != null) ? (cur.databaseCleanupJobMinute as Integer) : null,
                localBackupEnabled: (localFreq != null) ? (localFreq > 0) : null,
                cloudBackupEnabled: (cloudFreq != null) ? (cloudFreq > 0) : null,
                hasCloudBackupEntitlements: cur.hasCloudBackupEntitlements,
                hasCloudRestoreEntitlements: cur.hasCloudRestoreEntitlements,
                // Full local backups: database + File Manager files + radio data.
                hasFullLocalBackup: cur.hasFullLocalBackup,
                fullLocalBackupSupported: cur.fullLocalBackupSupported,
                fileManagerBackupExcludedCount: cur.fileManagerBackupExcludedCount,
                lastCloudBackupMessage: cur.lastCloudBackupMessage,
                lastNetworkBackupMessage: cur.lastNetworkBackupMessage,
                zwaveJsEnabled: cur.zwaveJsEnabled,
                zigbeeDisabled: cur.zigbeeDisabled,
                zwaveDisabled: cur.zwaveDisabled,
                note: "Frequencies are in DAYS (0=off). hour/minute is the daily backup time. The cloud-backup password is never returned. Change the schedule via hub_create_backup(schedule=...)."
            ]]
        } catch (Exception e) {
            mcpLogError("hub-admin", "backup schedule has a non-numeric field", e)
            return [ok: false, error: "schedule: the hub returned a non-numeric schedule field (/hub2/backup/json): ${e.message}"]
        }
    }.call(null)
}

// Network-share backup settings: GET /hub2/networkBackup/settings answers
// {enabled, networkPath, username, password}. `raw` (with the password) is only for the read-merge
// write; `settings` is what a response carries, with passwordSet instead of the password.
private Map _readNetworkBackupSettings() {
    try {
        def raw = hubInternalGet("/hub2/networkBackup/settings")
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        if (!(parsed instanceof Map)) return [ok: false, error: "networkBackup: the hub did not return readable settings (/hub2/networkBackup/settings)"]
        return [ok: true, raw: parsed, settings: [enabled: parsed.enabled == true, networkPath: parsed.networkPath ?: null,
                                                   username: parsed.username ?: null, passwordSet: (parsed.password ? true : false)]]
    } catch (Exception e) {
        return [ok: false, error: "networkBackup: could not read the network backup settings (/hub2/networkBackup/settings): ${e.message}"]
    }
}

private void _validateNetworkBackupArgs(spec) {
    if (!(spec instanceof Map) || spec.isEmpty()) {
        throw new IllegalArgumentException("networkBackup must be an object with at least one of enabled, networkPath, username, password.")
    }
    def known = ["enabled", "networkPath", "username", "password"]
    def unknown = spec.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown networkBackup field(s): ${unknown.join(', ')}. Valid: ${known.join(', ')}.")
    if (spec.containsKey("enabled") && !(spec.enabled instanceof Boolean)) throw new IllegalArgumentException("networkBackup.enabled must be true or false.")
    def notText = ["networkPath", "username", "password"].findAll { spec.get(it) != null && !(spec.get(it) instanceof String) }
    if (notText) throw new IllegalArgumentException("networkBackup ${notText.join(', ')} must be a string.")
}

// Read-merges the network-share settings (an omitted field keeps its value, the password included),
// POSTs them to /hub2/networkBackup/settings, and/or POSTs /hub2/networkBackup/test, as the UI does.
private Map _applyNetworkBackup(Map spec, boolean test, Map cur) {
    def merged = [enabled: cur.raw.enabled == true, networkPath: cur.raw.networkPath ?: "", username: cur.raw.username ?: "", password: cur.raw.password ?: ""]
    if (spec != null) {
        if (spec.containsKey("enabled")) merged.enabled = (spec.enabled == true)
        if (spec.containsKey("networkPath")) merged.networkPath = (spec.networkPath ?: "").toString()
        if (spec.containsKey("username")) merged.username = (spec.username ?: "").toString()
        if (spec.containsKey("password")) merged.password = (spec.password ?: "").toString()
    }
    def out = [success: true]
    try {
        if (spec != null) {
            def r = hubInternalPostJson("/hub2/networkBackup/settings", groovy.json.JsonOutput.toJson(merged))
            if (!(r instanceof Map) || r._unparseable) throw new IllegalStateException("the hub's answer was not readable")
            if (r.success != true) return [success: false, error: "The hub did not save the network backup settings: ${r.message ?: 'no reason given'}"]
            out.settingsSaved = true
        }
        if (test) {
            def t = hubInternalPostJson("/hub2/networkBackup/test", groovy.json.JsonOutput.toJson(merged))
            out.test = [success: (t instanceof Map && t.success == true), message: (t instanceof Map) ? t.message : t?.toString()]
            if (!out.test.success) {
                out.success = false
                out.error = "Network share test failed: ${out.test.message ?: 'no reason given'}"
                out.note = "Fix the share path or credentials and test again."
            }
        }
    } catch (Exception e) {
        mcpLogError("hub-admin", "network backup settings/test failed", e)
        Integer status = _httpStatusOf(e)
        def failed = [success: false, error: "Network backup request failed: ${_hubErrorMessage(e)}", settingsSaved: out.settingsSaved == true,
                      note: "Check the share path and credentials, then read the settings with hub_list_backups(scope='hub_local')."]
        if (spec != null && !out.settingsSaved && (status == null || status >= 500)) {
            failed.outcome = "unknown"
            failed.remove("settingsSaved")
            failed.note = "The network share settings may have been saved. Read them with hub_list_backups(scope='hub_local') before retrying."
        }
        return failed
    }
    out.networkBackup = [enabled: merged.enabled, networkPath: merged.networkPath ?: null, username: merged.username ?: null, passwordSet: merged.password ? true : false]
    if (out.test) out.networkBackup.test = out.test
    return out
}

// Starts a local backup and waits for it to finish: [confirmed, unreadable, seconds]. unreadable: the last
// status read failed, and without the status a listed backup may still be being written.
// Never read the reply here: the load makes the platform block this app's device calls about 13
// minutes later. So the request is asynchronous and the backup is confirmed from the hub's list.
// Only a NEWER entry proves a backup. An idle statusJson does not: it reads the same before the
// backup starts and after one that failed. The entry is listed while the hub is still writing the
// file, so a local backup in progress is waited for. During a cloud upload it is not: Hub Protect
// keeps backupInProgress true for minutes after the .lzf is written (issue #361).
private Map _awaitLocalBackup(String kind, Map request) {
    return { wrapped ->
        Long pre = _latestLocalHubBackupEpoch(kind)
        long t0 = now()
        def cookie = getHubSecurityCookie()
        asynchttpGet("backupResponseSink", [uri: hubBaseUri()] + request + (cookie ? [headers: [Cookie: cookie]] : [:]), [at: t0])
        // A background worker has no request waiting on it, only its 3-minute lease. Slow reads count
        // against the limit too.
        long waitMs = mrtrWorkerSliceStartedAt != null ? 150000L : 57000L
        def status = null
        for (int i = 0; i <= waitMs.intdiv(3000L); i++) {
            pauseExecution(3000)
            status = null
            try { status = _parseJsonOrNull(hubInternalGet("/hub/backup/statusJson", null, 10)) } catch (Exception ignored) { }
            boolean writing = status instanceof Map &&
                (kind == "full" ? status.fullLocalBackupInProgress == true : status.backupInProgress == true && status.cloudBackupInProgress != true)
            // Without a pre-trigger read, only an entry stamped since just before the trigger counts.
            Long newest = _latestLocalHubBackupEpoch(kind)
            if (status instanceof Map && !writing && newest != null && newest > (pre != null ? pre : t0 - 60000L)) return [confirmed: true]
            // The alert outlives the failure it reports, so it counts only once the hub refused this request.
            def refusal = kind == "full" && BACKUP_REFUSED_AT == t0 ?
                _hubAlertsJson()?.alertItems?.find { it instanceof Map && it.key == "FULL_LOCAL_BACKUP_FAILED" }?.message : null
            if (refusal) return [confirmed: false, refusal: stripAppConfigHtml(refusal)]
            if (now() - t0 >= waitMs) break
        }
        return [confirmed: false, unreadable: !(status instanceof Map), seconds: waitMs.intdiv(1000L)]
    }.call(null) as Map
}

// Full local backup (.tar.gz: database, File Manager files up to 100 MiB, and the data of radios that are on):
// GET /hub2/createFullLocalBackup, the create-and-download request the 2.5.2 UI sends on the LAN
// (/hub2/createLocalBackup?full=true is the Remote Admin form and 404s locally).
private Map _createFullLocalBackup(Map settingsDone, boolean settingsSaved) {
    def waited = _awaitLocalBackup("full", [path: "/hub2/createFullLocalBackup", timeout: 600])
    def out = [full: true] + settingsDone
    if (waited.refusal) {
        return out + (settingsSaved ? [partial: true] : [:]) + [success: false, confirmed: false, error: "The hub refused the full backup: ${waited.refusal}".toString(),
                note: "No full backup was made and the 24h destructive-confirm gate was not stamped. If the hub is short of disk space, delete File Manager files you no longer need, then retry. hub_list_files' freeSpaceBytes is File Manager's own allowance, not the disk space the hub means here."]
    }
    if (!waited.confirmed) {
        mcpLog("warn", "hub-admin", "Full backup triggered but completion was NOT confirmed within ${waited.seconds}s${waited.unreadable ? ' (statusJson was unreadable)' : ''}; destructive-confirm gate left unsatisfied")
        return out + [success: false, confirmed: false, outcome: "unknown",
                error: waited.unreadable ? "The full backup was requested, but the hub's backup status was unreadable, so it could not be confirmed as finished." :
                                           "The full backup was requested but did not finish within ${waited.seconds}s.",
                note: "A full backup with many File Manager files can take minutes. The hub lists it before the file is complete: rely on a new fullBackup:true entry in hub_list_backups(scope='hub_local') only once its size stops changing. A hub refusal shows in hub_get_logs(mode='mcp'). The 24h destructive-confirm gate was not stamped."]
    }
    def stamp = now()
    state.lastBackupTimestamp = stamp
    return out + [success: true, confirmed: true, message: "Full local backup created.",
            backupTimestamp: formatTimestamp(stamp), backupTimestampEpoch: stamp,
            note: "Listed with fullBackup:true in hub_list_backups(scope='hub_local'); restore it with hub_restore_backup(scope='hub_local', fileName=..., fullRestore={...})."]
}

// Copies a cloud backup into File Manager: POST /hub2/downloadCloudDatabaseBackup (the .lzf database)
// or /hub2/downloadCloudFilesBackup (the File Manager archive) with {fileName: <cloud path>, password}.
private Map _downloadCloudBackup(Map spec) {
    return { wrapped ->
        def part = (spec.part ?: "database").toString()
        String ext = (part == "files") ? ".tar.gz" : ".lzf"
        String name = "cloud-backup-${part}-${new Date(now()).format('yyyyMMdd-HHmmss')}${ext}"
        // The whole copy is held in memory, so it is sized first. The cloud list gives only the total (database
        // and files), so for this hub's own backup the largest local database backup stands in for the database.
        // The list also holds the account's other hubs.
        def total = _cloudBackupSize(spec.path.toString())
        if (part == "database" && total.size != null && total.hubUID && total.hubUID.toString() == _getHub2HubData()?.hubId?.toString()) {
            try {
                def local = _parseJsonOrNull(hubInternalGet("/hub2/localBackups"))
                Long db = (local instanceof List) ? local.findAll { it instanceof Map && it.fullBackup != true }.collect { _parseSizeBytes(it.fileSize ?: it.size) }.max() : null
                if (db != null) total.size = Math.min(total.size as long, db)
            } catch (Exception e) {
                mcpLog("warn", "hub-admin", "local backup list unreadable (${e.message})")
            }
        }
        if (total.size == null || total.size > 16L * 1024 * 1024) {
            return [success: false, cloudDownload: true,
                    error: (total.size == null) ? _sizeLookupError(total.reason, spec.path.toString(), "cloud") :
                                                  "That cloud backup's ${part} part is estimated at up to ${_mbText(total.size as long)}, over the 16 MB in-app limit.",
                    note: "Check the path with hub_list_backups(scope='hub_cloud'), or download it from Settings > Backup and Restore in the Hubitat web UI. Nothing was saved."]
        }
        try {
            def got = hubInternalBytes("POST", (part == "files") ? "/hub2/downloadCloudFilesBackup" : "/hub2/downloadCloudDatabaseBackup", null,
                                       [fileName: spec.path.toString(), password: (spec.cloudBackupPassword ?: "").toString()])
            // The estimate above can be too low: an old cloud database may be larger than every local one.
            if (got.oversize) return [success: false, cloudDownload: true, error: "That cloud backup's ${part} part was not copied: ${got.error}.",
                                      note: "Download it from Settings > Backup and Restore in the Hubitat web UI. Nothing was saved."]
            byte[] bytes = got.bytes
            if (!bytes || bytes.length == 0) {
                return [success: false, cloudDownload: true, error: "The hub returned no backup for that cloud path${got.error ? ': ' + got.error : '.'}",
                        note: "Check the path and the cloud backup password (hub_list_backups(scope='hub_cloud')). Nothing was saved."]
            }
            if (!((part == "files") ? _isGzip(bytes) : _isH2Database(bytes))) {
                return [success: false, cloudDownload: true, error: "The hub's reply is not a ${part} backup: ${_bytesPreview(bytes)}",
                        note: "Check the path and the cloud backup password. Nothing was saved."]
            }
            uploadHubFile(name, bytes)
            return [success: true, cloudDownload: true, part: part, fileName: name, sizeBytes: bytes.length,
                    message: "Cloud backup ${part} saved to File Manager as ${name}.",
                    note: "Download it from http://<HUB_IP>/local/${name}."]
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception e) {
            mcpLogError("hub-admin", "cloud backup download failed", e)
            return [success: false, cloudDownload: true, error: "Cloud backup download failed: ${e.message}",
                    note: "Check the path and the cloud backup password (hub_list_backups(scope='hub_cloud')), and that File Manager has room for the file."]
        }
    }.call(null) as Map
}

// Fetch + normalize the hub-DB backup lists (GET /hub2/localBackups, /hub2/cloudBackups). Used by
// toolListItemBackups when scope includes hub-DB. Returns [local: [...], cloud: [...], errors: [...]].
private _listHubBackups(boolean wantLocal, boolean wantCloud) {
    def out = [local: null, cloud: null, errors: []]
    if (wantLocal) {
        try {
            def raw = hubInternalGet("/hub2/localBackups")
            def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : []
            // fullBackup entries (.tar.gz: database + File Manager + radio data) are listed with the
            // database-only .lzf ones but restore only through Hubitat's full-restore flow.
            out.local = (parsed instanceof List) ? parsed.collect {
                [name: it.name, createTime: it.createTime, createTimeOrig: it.createTimeOrig, size: it.fileSize != null ? it.fileSize : it.size,
                 fullBackup: it.fullBackup == true, hasZWave: it.hasZWave == true, hasZigbee: it.hasZigbee == true,
                 platformVersion: it.platformVersion]
            } : []
        } catch (Exception e) { mcpLogError("hub-admin", "list local hub backups failed", e); out.errors << "local: ${e.message}" }
    }
    if (wantCloud) {
        try {
            def raw = hubInternalGet("/hub2/cloudBackups", [reload: false])
            def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : [:]
            def list = (parsed instanceof Map) ? (parsed.backups ?: []) : []
            // The list covers every hub on the account; thisHub is left out when either hub id is unreadable.
            String mine = list ? _getHub2HubData()?.hubId?.toString() : null
            out.cloud = list.collect {
                [path: it.path, createTime: it.createTime, size: it.fileSize, hubVersion: it.hubVersion, hubName: it.hubName] +
                    (mine && it.hubUID ? [thisHub: it.hubUID.toString() == mine] : [:])
            }
        } catch (Exception e) { mcpLogError("hub-admin", "list cloud hub backups failed", e); out.errors << "cloud: ${e.message}" }
    }
    return out
}

// A backup's size from the hub's own list: [size: bytes] or [reason: unreadable | notListed | sizeUnknown].
private Map _localBackupSize(String fileName) {
    def parsed
    try {
        parsed = _parseJsonOrNull(hubInternalGet("/hub2/localBackups"))
    } catch (Exception e) {
        mcpLog("warn", "hub-admin", "local backup list unreadable (${e.message})")
    }
    if (!(parsed instanceof List)) return [reason: "unreadable"]
    def entry = parsed.find { it instanceof Map && it.name?.toString() == fileName }
    if (entry == null) return [reason: "notListed"]
    Long size = _parseSizeBytes(entry.fileSize ?: entry.size)
    return (size != null) ? [size: size] : [reason: "sizeUnknown"]
}

// The cloud list gives each backup's total size: an upper bound for either part of it.
private Map _cloudBackupSize(String path) {
    def parsed
    try {
        parsed = _parseJsonOrNull(hubInternalGet("/hub2/cloudBackups", [reload: false]))
    } catch (Exception e) {
        mcpLog("warn", "hub-admin", "cloud backup list unreadable (${e.message})")
    }
    if (!(parsed instanceof Map) || !(parsed.backups instanceof List)) return [reason: "unreadable"]
    def entry = parsed.backups.find { it instanceof Map && it.path?.toString() == path }
    if (entry == null) return [reason: "notListed"]
    Long size = _parseSizeBytes(entry.fileSize)
    return (size != null) ? [size: size, hubUID: entry.hubUID] : [reason: "sizeUnknown"]
}

private String _sizeLookupError(String reason, String name, String where) {
    if (reason == "notListed") return "No backup '${name}' is in the hub's ${where} backup list.".toString()
    if (reason == "unreadable") return "The hub's ${where} backup list could not be read, so the size of '${name}' is unknown and it was not downloaded.".toString()
    return "The hub's ${where} backup list gives no size for '${name}', so it was not downloaded.".toString()
}

// "7 MB" / "512 KB" / a bare byte count -> bytes; null when it is not one of those.
private Long _parseSizeBytes(value) {
    def m = value?.toString() =~ /(?i)^\s*([\d.]+)\s*(B|KB|MB|GB)?\s*$/
    if (!m.find()) return null
    def mult = [B: 1L, KB: 1024L, MB: 1024L * 1024, GB: 1024L * 1024 * 1024].get((m.group(2) ?: "B").toUpperCase())
    return ((m.group(1) as BigDecimal) * mult) as Long
}

// A full local backup as the hub lists it (fullBackup:true); the .tar.gz name decides when the list
// is unreadable or does not list the file.
private boolean _isFullLocalHubBackup(String fileName) {
    try {
        def raw = hubInternalGet("/hub2/localBackups")
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        def entry = (parsed instanceof List) ? parsed.find { it instanceof Map && it.name?.toString() == fileName } : null
        if (entry != null) return entry.fullBackup == true
    } catch (Exception e) {
        mcpLog("warn", "hub-admin", "_isFullLocalHubBackup: local backup list unreadable (${e.message}); deciding from the file name")
    }
    return fileName.toLowerCase().endsWith(".tar.gz")
}

// fullRestore options for a full (.tar.gz) backup: what to restore beyond the database. Validated
// before anything is fetched or sent.
private Map _fullRestoreOptions(opts) {
    if (opts != null && !(opts instanceof Map)) throw new IllegalArgumentException("fullRestore must be an object: {restoreZigbee, restoreZwave, restoreFiles, deleteExistingFiles, allowZwaveFirmwareMismatch} (all booleans, default false).")
    def known = ["restoreZigbee", "restoreZwave", "restoreFiles", "deleteExistingFiles", "allowZwaveFirmwareMismatch"]
    def m = (opts ?: [:]) as Map
    def unknown = m.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown fullRestore field(s): ${unknown.join(', ')}. Valid: ${known.join(', ')}.")
    def notBool = m.findAll { k, v -> v != null && !(v instanceof Boolean) }.keySet()
    if (notBool) throw new IllegalArgumentException("fullRestore field(s) ${notBool.join(', ')} must be true or false.")
    if (m.deleteExistingFiles == true && m.restoreFiles != true) throw new IllegalArgumentException("fullRestore.deleteExistingFiles applies only with restoreFiles=true.")
    return known.collectEntries { k -> [(k): m.get(k) == true] }
}

// Full restore as the 2.5.2 UI runs it: multipart-upload the .tar.gz to /hub2/uploadFullLocalBackup,
// then GET /hub2/restoreFullLocalBackup with the restore choices. The hub reboots on success.
private Map _restoreFullFromBytes(String location, byte[] bytes, String fileName, Map opts) {
    if (!_isGzip(bytes)) {
        return [success: false, type: "hub-full", location: location, error: "That is not a full backup archive (.tar.gz): ${_bytesPreview(bytes)}", note: "Nothing was restored."]
    }
    int maxBytes = 16 * 1024 * 1024
    if (bytes.length > maxBytes) {
        return [success: false, type: "hub-full", location: location,
                error: "The full backup is ${_mbText(bytes.length as long)}, over the 16 MB in-app limit.",
                note: "Restore a large full backup from Settings > Backup and Restore in the Hubitat web UI (it accepts up to 150 MB). Nothing was restored."]
    }
    def up
    try {
        up = _postMultipartBackup("/hub2/uploadFullLocalBackup", "uploadFile", fileName, bytes)
    } catch (Exception e) {
        mcpLogError("hub-admin", "full backup upload failed", e)
        return [success: false, type: "hub-full", location: location, error: "Upload of the full backup failed: ${e.message}", note: "Nothing was restored."]
    }
    if (!(up instanceof Map) || up.success != true) {
        return [success: false, type: "hub-full", location: location,
                error: "Upload of the full backup failed: ${(up instanceof Map) ? (up.message ?: up.error ?: 'hub rejected the upload') : 'unexpected response'}",
                note: "Nothing was restored."]
    }
    def r
    try {
        def q = [suppressZWaveFirmwareMismatchHubNewer: opts.allowZwaveFirmwareMismatch, restoreZb: opts.restoreZigbee, restoreZw: opts.restoreZwave,
                 restoreFiles: opts.restoreFiles, deleteExistingFiles: opts.deleteExistingFiles, t: now()]
        r = _parseJsonOrNull(hubInternalGet("/hub2/restoreFullLocalBackup", q, 120))
        if (!(r instanceof Map)) throw new IllegalStateException("the hub's answer was not readable")
    } catch (Exception e) {
        mcpLogError("hub-admin", "full backup restore request failed", e)
        return _restoreRequestFailed("hub-full", location, e)
    }
    if (r.success == true) {
        return [success: true, type: "hub-full", location: location, restored: [database: true, zigbee: opts.restoreZigbee, zwave: opts.restoreZwave, files: opts.restoreFiles],
                message: "Full restore accepted — the hub is rebooting now and will be unreachable for several minutes.",
                note: "Re-check hub reachability after the reboot."]
    }
    def out = [success: false, type: "hub-full", location: location, response: r]
    if (r.zwaveFirmwareMismatchHubNewer) {
        out.error = "The hub's Z-Wave radio firmware is newer than the backup's."
        out.note = "Nothing was restored. Retry with fullRestore.allowZwaveFirmwareMismatch=true to restore anyway, or leave restoreZwave false."
    } else if (r.zwaveFirmwareMismatchBackupNewer) {
        out.error = "The backup's Z-Wave radio firmware is newer than the hub's."
        out.note = "Nothing was restored. Update the hub's Z-Wave radio firmware first, or restore with restoreZwave false."
    } else if (r.zwaveStackMismatch) {
        out.error = r.zwaveStackMismatchMessage ?: "The backup was made on a different Z-Wave stack (${r.backupZWaveStack}) than the hub runs (${r.activeZWaveStack})."
        out.note = "Nothing was restored. Switch the Z-Wave stack with hub_set_zwave(zwaveJs=...) first, or restore with restoreZwave false."
    } else {
        out.error = r.message ?: "the hub did not report success"
        out += _failedRestoreNote(r, "The backup uploaded but the restore did not confirm — verify hub state.")
    }
    return out
}

// A failed cloud or full restore can still have replaced some parts; the hub's answer flags each one, and its page shows them.
private Map _failedRestoreNote(Map r, String nothingDone) {
    def done = [database: "database", zigbee: "Zigbee", zwave: "Z-Wave", fileManager: "File Manager files"].findAll { k, v -> r.get(k) == true }.values() as List
    return done ? [partial: true, restoredParts: done, note: "The restore failed, but the hub reports these parts as restored: ${done.join(', ')}. Check the hub before retrying.".toString()] : [note: nothingDone]
}

// A restore request that threw. An HTTP 4xx means the hub refused it; after a timeout, a dropped connection,
// an HTTP 5xx or an unreadable answer the hub may already be rebooting into the restore.
private Map _restoreRequestFailed(String type, String location, Exception e) {
    Integer status = _httpStatusOf(e)
    if (status != null && status < 500) {
        return [success: false, type: type, location: location, error: "The hub refused the restore: ${_hubErrorMessage(e)}", note: "Nothing was restored."]
    }
    return [success: false, type: type, location: location, outcome: "unknown", error: "The restore was not confirmed: ${_hubErrorMessage(e)}",
            note: "The hub may be rebooting into the restore. Do not resend: wait a few minutes, then check hub_get_info (uptime) before deciding."]
}

// A full backup on this hub: the UI can only download and re-upload it, so do exactly that. The
// listed size ("7 MB", whole megabytes) is checked first; the download's own size catches rounding.
private Map _restoreLocalFullBackup(String fileName, Map opts) {
    def listed = _localBackupSize(fileName)
    if (listed.size == null) {
        return [success: false, type: "hub-full", location: "hub_local", error: _sizeLookupError(listed.reason, fileName, "local"),
                note: "Nothing was restored. Check the name with hub_list_backups(scope='hub_local'), or restore it from Settings > Backup and Restore in the Hubitat web UI."]
    }
    if (listed.size > 16L * 1024 * 1024) {
        return [success: false, type: "hub-full", location: "hub_local", error: "The full backup is ${_mbText(listed.size as long)}, over the 16 MB in-app limit.",
                note: "Restore a large full backup from Settings > Backup and Restore in the Hubitat web UI (it accepts up to 150 MB). Nothing was restored."]
    }
    def got
    try {
        got = hubInternalBytes("GET", "/hub2/downloadLocalBackup", [fileName: fileName])
    } catch (Exception e) {
        return [success: false, type: "hub-full", location: "hub_local", error: "Could not read the full backup '${fileName}': ${e.message}", note: "Nothing was restored."]
    }
    if (got.oversize) {
        return [success: false, type: "hub-full", location: "hub_local", error: "The full backup was not read: ${got.error}.",
                note: "Restore a large full backup from Settings > Backup and Restore in the Hubitat web UI (it accepts up to 150 MB). Nothing was restored."]
    }
    byte[] bytes = got.bytes
    if (!bytes || bytes.length == 0) {
        return [success: false, type: "hub-full", location: "hub_local", error: "The hub returned no backup for '${fileName}'${got.error ? ': ' + got.error : '.'}", note: "Nothing was restored."]
    }
    return _restoreFullFromBytes("hub_local", bytes, fileName, opts)
}

// Hub-DB restore. BOTH reboot the hub. Confirm-gated by the caller (toolRestoreItemBackup). A full
// local backup goes to the download/upload/restoreFullLocalBackup flow instead (_restoreLocalFullBackup).
// Wire format verified against vue-hub2-backup-restore.min.js:
//   local: GET /hub2/restoreLocalBackup?fileName=<name>
//   cloud: GET /hub2/restoreCloudBackup?fileName=<path>&restorePassword=<pwd>&restoreZb=&restoreZw=&restoreFiles=&deleteExistingFiles=&t=<ms>
// Cloud restores the DATABASE only by default (radios/files NOT restored) -- the safe minimal default.
private _restoreHubBackup(String location, Map args) {
    String path
    Map query
    if (location == "hub_local") {
        if (!args.fileName) throw new IllegalArgumentException("scope=hub_local restore requires fileName (from hub_list_backups scope=hub_local)")
        def fullOpts = (args.fullRestore != null) ? _fullRestoreOptions(args.fullRestore) : null
        if (_isFullLocalHubBackup(args.fileName.toString())) {
            // A full backup never goes to the database restore: route it through the full-restore flow.
            return _restoreLocalFullBackup(args.fileName.toString(), fullOpts ?: _fullRestoreOptions(null))
        }
        if (fullOpts != null) throw new IllegalArgumentException("fullRestore applies only to a full backup (fullBackup:true in hub_list_backups); '${args.fileName}' is a database backup.")
        path = "/hub2/restoreLocalBackup"
        query = [fileName: args.fileName.toString()]
    } else {
        if (!args.path) throw new IllegalArgumentException("scope=hub_cloud restore requires path (the cloud backup's `path` from hub_list_backups scope=hub_cloud)")
        if (args.fullRestore != null) throw new IllegalArgumentException("fullRestore does not apply to scope=hub_cloud: a cloud restore brings back the database only.")
        path = "/hub2/restoreCloudBackup"
        query = [
            fileName: args.path.toString(),                       // the cloud backup id is its `path`
            restorePassword: (args.cloudBackupPassword ?: "").toString(),  // optional: not every cloud backup has one
            restoreZb: false, restoreZw: false, restoreFiles: false, deleteExistingFiles: false,
            suppressZWaveFirmwareMismatchHubNewer: false,
            t: now()
        ]
    }
    def parsed
    try {
        parsed = _parseJsonOrNull(hubInternalGet(path, query, 120))
        if (!(parsed instanceof Map)) throw new IllegalStateException("the hub's answer was not readable")
    } catch (Exception e) {
        mcpLogError("hub-admin", "hub-DB restore request failed", e)
        return _restoreRequestFailed("hub-db", location, e)
    }
    if (parsed.success == true) {
        return [success: true, type: "hub-db", location: location,
                message: "Hub-DB restore accepted — the hub is rebooting now and will be unreachable for several minutes.",
                note: "Re-check hub reachability after the reboot; the database has been replaced from the backup."]
    }
    return [success: false, type: "hub-db", location: location,
            error: parsed.message ?: parsed.error ?: "hub reported failure"] +
            _failedRestoreNote(parsed, "Nothing was restored. Verify the backup exists with hub_list_backups${location == 'hub_cloud' ? ', and cloudBackupPassword if the backup has one' : ''}.")
}

def toolDeleteHubBackup(args) {
    args = args ?: [:]
    def scope = args.scope
    if (!(scope in ["hub_local", "hub_cloud"])) {
        throw new IllegalArgumentException("scope must be 'hub_local' or 'hub_cloud'. For hub_local pass fileName; for hub_cloud pass path (both from hub_list_backups).")
    }
    boolean local = scope == "hub_local"
    if (local && !args.fileName) throw new IllegalArgumentException("scope=hub_local requires fileName (from hub_list_backups scope=hub_local)")
    if (!local && !args.path) throw new IllegalArgumentException("scope=hub_cloud requires path (from hub_list_backups scope=hub_cloud)")
    requireDestructiveConfirm(args.confirm)
    try {
        def raw = local ? hubInternalGet("/hub2/deleteLocalBackup", [fileName: args.fileName.toString()]) :
                          hubInternalGet("/hub2/deleteCloudBackup", [path: args.path.toString()])
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        if (!(parsed instanceof Map)) throw new IllegalStateException("the hub's answer was not readable")
        if (parsed.success == true) {
            def out = [success: true, scope: scope, message: "Hub-DB ${local ? 'local' : 'cloud'} backup deleted."]
            if (!local) out.note = "The hub's cloud list can still show it for about five minutes."
            return out
        }
        def error = parsed.message ?: parsed.error
        // The hub gives no reason with a bare {success:false}; its list shows whether the name is unknown.
        if (!error) {
            String name = (local ? args.fileName : args.path).toString()
            Map listed = local ? _localBackupSize(name) : _cloudBackupSize(name)
            error = (listed.reason == "notListed") ? "No backup '${name}' is in the hub's ${local ? 'local' : 'cloud'} backup list.".toString() : "hub reported failure"
        }
        return [success: false, scope: scope, error: error,
                note: "Nothing was deleted. Verify the backup exists with hub_list_backups(scope='${scope}')."]
    } catch (Exception e) {
        mcpLogError("hub-admin", "hub-DB backup delete failed", e)
        Integer status = _httpStatusOf(e)
        if (status == null || status >= 500) {
            return [success: false, scope: scope, outcome: "unknown", error: "The backup delete was not confirmed: ${_hubErrorMessage(e)}",
                    note: "The backup may already be deleted. ${local ? 'Check' : 'The cloud list can still show a deleted backup for about five minutes: wait, then check'} hub_list_backups(scope='${scope}') before retrying."]
        }
        return [success: false, scope: scope, error: _hubErrorMessage(e), note: "Nothing was deleted."]
    }
}

// scope=hub_uploaded: fetch a backup from backupUrl and restore it. The fetched bytes decide the
// route: a gzip archive is a full backup (multipart to /hub2/uploadFullLocalBackup, then
// restoreFullLocalBackup); an H2 database (.lzf) goes to /hub2/uploadBackup + /hub2/restoreUploadedBackup.
// Both reboot. The use case is migrating a backup from ANOTHER hub or restoring an archived off-hub
// file (if the backup is already on this hub, use hub_local/hub_cloud). OPEN-WORLD: it fetches
// backupUrl. Confirm-gated by the caller. The multipart path is unit-tested, not run on a live hub.
private _restoreUploadedBackup(Map args) {
    if (!args.backupUrl) throw new IllegalArgumentException("scope=hub_uploaded restore requires backupUrl (an http(s) URL to the .lzf database backup or the .tar.gz full backup to upload and restore)")
    def url = args.backupUrl.toString()
    _requireBackupUrl(url, "backupUrl")
    String urlPath = url.tokenize("?")[0]
    boolean lzfUrl = urlPath.toLowerCase().endsWith(".lzf")
    if (args.fullRestore != null && lzfUrl) {
        throw new IllegalArgumentException("fullRestore applies only to a full .tar.gz backup; backupUrl points at a .lzf database backup.")
    }
    def opts = (args.fullRestore != null) ? _fullRestoreOptions(args.fullRestore) : null
    // 8 MB for a .lzf, 16 MB otherwise.
    def got = _fetchCappedBackup(url, (lzfUrl ? 8L : 16L) * 1024 * 1024)
    if (got.error) {
        return [success: false, type: lzfUrl ? "hub-db" : "hub-uploaded", location: "hub_uploaded", error: "backupUrl: ${got.error}",
                note: "Nothing was restored. Verify the URL is reachable from the hub, or restore from Settings > Backup and Restore in the Hubitat web UI."]
    }
    byte[] fileBytes = got.bytes
    if (_isGzip(fileBytes)) {
        // The file name is the URL path's last segment (never the host of a path-less URL).
        def segs = urlPath.replaceFirst(/(?i)^https?:\/\/[^\/]*/, "").tokenize("/")
        String seg = segs ? segs[-1] : null
        return _restoreFullFromBytes("hub_uploaded", fileBytes, (seg && seg.contains(".")) ? seg : "full-backup.tar.gz", opts ?: _fullRestoreOptions(null))
    }
    if (opts != null) {
        return [success: false, type: "hub-full", location: "hub_uploaded", error: "fullRestore needs a full backup archive (.tar.gz); backupUrl serves something else: ${_bytesPreview(fileBytes)}",
                note: "Nothing was restored."]
    }
    if (!_isH2Database(fileBytes)) {
        return [success: false, type: "hub-db", location: "hub_uploaded", error: "backupUrl does not serve a hub backup (.lzf database or .tar.gz full backup): ${_bytesPreview(fileBytes)}",
                note: "Nothing was restored."]
    }
    // The multipart body is built in memory; the browser path itself caps database backups at 15 MB.
    int maxUploadBytes = 8 * 1024 * 1024
    if (fileBytes.length > maxUploadBytes) {
        return [success: false, type: "hub-db", location: "hub_uploaded",
                error: "Backup is ${(fileBytes.length / (1024 * 1024)) as int} MB, over the ${maxUploadBytes / (1024 * 1024)} MB in-app upload limit.",
                note: "Restore a very large backup via the Hubitat UI (Settings -> Backup and Restore), not this tool. Nothing was restored."]
    }
    def up
    try {
        up = _postMultipartBackup("/hub2/uploadBackup", "uploadFile", "uploaded.lzf", fileBytes)
    } catch (Exception e) {
        mcpLogError("hub-admin", "uploaded-backup upload failed", e)
        return [success: false, type: "hub-db", location: "hub_uploaded", error: "Upload to the hub failed: ${e.message}", note: "Nothing was restored."]
    }
    if (!(up instanceof Map && up.success == true)) {
        return [success: false, type: "hub-db", location: "hub_uploaded",
                error: "Upload to the hub failed: ${(up instanceof Map) ? (up.message ?: up.error ?: 'hub rejected the upload') : 'unexpected response'}",
                note: "Nothing was restored."]
    }
    def parsed
    try {
        parsed = _parseJsonOrNull(hubInternalGet("/hub2/restoreUploadedBackup", null, 120))
        if (!(parsed instanceof Map)) throw new IllegalStateException("the hub's answer was not readable")
    } catch (Exception e) {
        mcpLogError("hub-admin", "uploaded-backup restore request failed", e)
        return _restoreRequestFailed("hub-db", "hub_uploaded", e)
    }
    if (parsed.success == true) {
        return [success: true, type: "hub-db", location: "hub_uploaded",
                message: "Uploaded backup accepted — the hub is rebooting now to restore it.",
                note: "Re-check hub reachability after the reboot; the database is being replaced from the uploaded backup."]
    }
    return [success: false, type: "hub-db", location: "hub_uploaded",
            error: parsed.message ?: parsed.error ?: "restore did not report success",
            note: "The backup uploaded but the restore did not confirm — verify hub state."]
}

def _getAllToolDefinitions_partItemBackups() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = { [
        // ==================== Hub-DB (whole-hub) backup tools — issue #259 item #1 ====================
        [
            name: "hub_create_backup",
            description: """Create a hub-database backup. Destructive tools require one within 24h.[[FLAT_TRIM]] full=true makes a full local backup (database, File Manager files, radio data); cloud=true uploads a new cloud backup; cloudDownload copies a cloud backup into File Manager. schedule / networkBackup change the backup settings (scheduleOnly=true: settings only, no backup). Needs no prior backup itself. See hub_get_tool_guide(section='backup').[[/FLAT_TRIM]]
[[FLAT_TRIM]]
A transport drop can lose the response while the hub still commits this write; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    confirm: [type: "boolean", description: "true to create a backup now (omit with scheduleOnly)."],
                    mock: [type: "boolean", description: "Developer Mode only: stamp the 24h gate record; no real backup (test envs)."],
                    mockEpoch: [type: "integer", description: "Developer Mode only, with mock=true: epoch-millis to stamp instead of now (test envs)."],
                    cloud: [type: "boolean", description: "Back up to the Hubitat cloud now; send alone with confirm.[[FLAT_TRIM]] Needs a cloud backup subscription. Does not update the 24h backup record; destructive tools need a local backup.[[/FLAT_TRIM]]"],
                    schedule: [type: "object", description: "Optional: set the automatic-backup schedule.[[FLAT_TRIM]] Omitted fields keep their value. Without cloudBackupPassword the stored one is kept.[[/FLAT_TRIM]]", properties: [
                        hour: [type: "integer", description: "[[FLAT_TRIM]]0-23[[/FLAT_TRIM]]"],
                        minute: [type: "integer", description: "[[FLAT_TRIM]]0-59[[/FLAT_TRIM]]"],
                        localBackupFrequency: [type: "integer", enum: [0, 1, 2, 3, 5, 7, 14, 21, 28], description: "[[FLAT_TRIM]]Days; 0=off[[/FLAT_TRIM]]"],
                        cloudBackupFrequency: [type: "integer", enum: [0, 1, 2, 3, 5, 7, 14, 21, 28], description: "[[FLAT_TRIM]]Days; 0=off[[/FLAT_TRIM]]"],
                        cloudBackupPassword: [type: "string", description: "[[FLAT_TRIM]]Cloud-backup encryption password[[/FLAT_TRIM]]"]
                    ]],
                    scheduleOnly: [type: "boolean", description: "With schedule/networkBackup: settings only, no backup now."],
                    full: [type: "boolean", description: "[[FLAT_TRIM]]Full local backup (Full Local Backup subscription); replaces the last one made this way.[[/FLAT_TRIM]]"],
                    networkBackup: [type: "object", description: "[[FLAT_TRIM]]Network-share backup: {enabled?, networkPath?, username?, password?}.[[/FLAT_TRIM]]"],
                    testNetworkBackup: [type: "boolean", description: "[[FLAT_TRIM]]Test the network share.[[/FLAT_TRIM]]"],
                    cloudDownload: [type: "object", description: "[[FLAT_TRIM]]{path, cloudBackupPassword?, part? (database|files)}; send alone.[[/FLAT_TRIM]]"],
                    args: [type: "object"]
                ]
            ]
        ],
        [
            name: "hub_delete_backup",
            description: """⚠️ Delete a whole-hub database backup (DESTRUCTIVE; tell the user first). Write master + confirm + a recent backup.""",
            inputSchema: [
                type: "object",
                properties: [
                    scope: [type: "string", enum: ["hub_local", "hub_cloud"], description: "Which store to delete from."],
                    fileName: [type: "string", description: "scope=hub_local: backup name from hub_list_backups."],
                    path: [type: "string", description: "scope=hub_cloud: backup path from hub_list_backups."],
                    confirm: [type: "boolean", description: "REQUIRED true. Confirms the delete."]
                ],
                required: ["scope", "confirm"]
            ]
        ],
        // ==================== Source-code item backup tools ====================
        [
            name: "hub_list_backups",
            description: "List backups: scope=source (default; auto-created code and rule backups, each with a backupKey) | hub_local | hub_cloud | hub | all. Read-only.[[FLAT_TRIM]] The hub scopes also return the automatic-backup `schedule` and the `networkBackup` share settings. See hub_get_tool_guide(section='backup').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    scope: [type: "string", enum: ["source", "hub_local", "hub_cloud", "hub", "all"], description: "Which backups to list; default source."],
                    cursor: [type: "string", description: "[[FLAT_TRIM]]Source backups page 50 at a time, newest first. [[/FLAT_TRIM]]Pass the returned nextCursor to continue."]
                ],
                required: []
            ]
        ],
        [
            name: "hub_get_backup",
            description: "Read the saved source code from one backup. Call hub_list_backups first to find the backupKey.[[FLAT_TRIM]] To re-apply it use hub_restore_backup. See hub_get_tool_guide(section='backup').[[/FLAT_TRIM]] Read-only.",
            inputSchema: [
                type: "object",
                properties: [
                    backupKey: [type: "string", description: "backupKey from hub_list_backups[[FLAT_TRIM]] (e.g. app_123, driver_456 or library_42)[[/FLAT_TRIM]]."]
                ],
                required: ["backupKey"]
            ]
        ],
        [
            name: "hub_restore_backup",
            description: """⚠️ Restore a backup — tell the user first; hub-DB scopes REBOOT the hub.[[FLAT_TRIM]] scope=source (default): an app/driver/library/rule by backupKey, or an edited rule snapshot by sourceFile; a deleted rule or app, or one with preserveRuleId:false, comes back as a copy with a NEW id (read ruleId). scope=hub_local/hub_cloud: the WHOLE hub DB (hub_local→fileName; hub_cloud→path, +cloudBackupPassword if set); fullRestore picks radios/files for a full backup. scope=hub_uploaded: upload a backup from backupUrl, then restore (open-world). See hub_get_tool_guide(section='backup').[[/FLAT_TRIM]] Write master + confirm.
A transport drop can lose the response while the hub still commits this write; verify current hub state before retrying.[[FLAT_TRIM]] See hub_get_tool_guide(section='slow_ops').[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    scope: [type: "string", enum: ["source", "hub_local", "hub_cloud", "hub_uploaded"], description: "Default source."],
                    backupKey: [type: "string", description: "scope=source: backupKey from hub_list_backups (e.g. app_123)."],
                    sourceFile: [type: "string", description: "scope=source: File Manager JSON copy of a rule snapshot, instead of backupKey.[[FLAT_TRIM]] An unindexed copy of a complete native-rule-edit-v1 snapshot, restored to its existing original rule.[[/FLAT_TRIM]]"],
                    fileName: [type: "string", description: "scope=hub_local: backup name from hub_list_backups."],
                    path: [type: "string", description: "scope=hub_cloud: `path` from hub_list_backups."],
                    cloudBackupPassword: [type: "string", description: "scope=hub_cloud: the backup's password, if one was set."],
                    backupUrl: [type: "string", description: "scope=hub_uploaded: http(s) URL of the .lzf or full .tar.gz."],
                    fullRestore: [type: "object", description: "[[FLAT_TRIM]]Full backups: {restoreZigbee?, restoreZwave?, restoreFiles?, deleteExistingFiles?, allowZwaveFirmwareMismatch?} (default false).[[/FLAT_TRIM]]"],
                    preserveRuleId: [type: "boolean", description: "Keep the rule id (default true).[[FLAT_TRIM]] true: restore an RM/native app backup in place; complete rule snapshots, including complete older formats, replay native state and settings. Incomplete older snapshots use compatibility settings replay. false: restore a rule or app backupKey that carries the hub's export as a copy with a NEW id, deleting the old one once the copy matches the backup; a Button Rule cannot be copied and is restored in place. When the original rule or app no longer exists the snapshot is recreated under a NEW id even with true. sourceFile requires true or omitted.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "REQUIRED true. Confirms the restore (hub-DB scopes reboot)."],
                ],
                required: ["confirm"]
            ]
        ],
    ] }
    return defs()
}

def _readOnlyToolNames_partItemBackups() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Code and rule backups (read); hub_list_backups also folds in the hub-DB schedule read
        "hub_list_backups", "hub_get_backup"
    ]
}

def _idempotentWriteToolNames_partItemBackups() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // hub_restore_backup is not here: its hub scopes reboot the hub on every call.
        // hub_create_backup is deliberately NOT here -- each call makes a fresh backup.
        // A repeated delete changes nothing more; it only reports that the backup is gone.
        "hub_delete_backup"
    ]
}

def _openWorldToolNames_partItemBackups() {
    // Each can reach the internet in one of its modes (restore fetches backupUrl; create and delete
    // reach the Hubitat cloud), and the MCP openWorldHint is per-tool, not per-scope. Contributed to
    // the app's getOpenWorldToolNames() aggregator.
    return ["hub_create_backup", "hub_delete_backup", "hub_restore_backup"]
}

def _toolDisplayMeta_partItemBackups() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        hub_create_backup: [title: "Create Hub Backup", summary: "Create a database, full local or cloud backup, set backup schedule and network share, or copy a cloud backup."],
        hub_delete_backup: [title: "Delete Hub Backup", summary: "Delete a whole-hub database backup (local or cloud)."],
        hub_list_backups: [title: "List Backups", summary: "List code and rule backups and (by scope) hub database/full backups plus the backup schedule and network share."],
        hub_get_backup: [title: "Get Code Backup", summary: "Read source code from a backup."],
        hub_restore_backup: [title: "Restore Backup", summary: "Restore a code/rule backup, or (by scope) the whole hub database."]
    ]
}
