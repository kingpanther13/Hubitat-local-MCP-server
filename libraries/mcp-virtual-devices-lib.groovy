library(name: "McpVirtualDevicesLib", namespace: "mcp", author: "kingpanther13", description: "MCP-managed virtual device tool implementations (hub_manage_virtual_device) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

def toolManageVirtualDevice(args) {
    def action = args.action
    if (!action) {
        throw new IllegalArgumentException("action is required. Use 'create' or 'delete'.")
    }
    switch (action) {
        case "create":
            // Treat blank-after-trim deviceType as absent (Groovy truthiness treats "" as false but "  " as true).
            def deviceTypeRaw = args.deviceType
            def deviceTypeTrimmed = (deviceTypeRaw instanceof String) ? deviceTypeRaw.trim() : (deviceTypeRaw ? deviceTypeRaw.toString().trim() : null)
            def hasDeviceType = deviceTypeTrimmed as boolean
            def hasCustomDriver = args.customDriver != null
            if (hasDeviceType && hasCustomDriver) {
                throw new IllegalArgumentException("deviceType and customDriver are mutually exclusive. Provide ONE: deviceType for built-in virtual drivers, or customDriver={namespace, name} for user-installed drivers.")
            }
            // Blank-after-trim deviceType with customDriver present: reject with mutex error rather than silently routing.
            if (!hasDeviceType && deviceTypeRaw != null && hasCustomDriver) {
                throw new IllegalArgumentException("deviceType and customDriver are mutually exclusive. Provide ONE: deviceType for built-in virtual drivers, or customDriver={namespace, name} for user-installed drivers.")
            }
            if (!hasDeviceType && !hasCustomDriver) {
                throw new IllegalArgumentException("Either deviceType or customDriver is required for action='create'. deviceType is the name of one of the hub's built-in Virtual drivers, e.g. 'Virtual Switch' (an unknown name lists them all). For user-installed drivers use customDriver={namespace, name}.")
            }
            if (args.deviceLabel == null) throw new IllegalArgumentException("deviceLabel is required for action='create'.")
            // An empty deviceNetworkId counts as omitted.
            [deviceLabel: args.deviceLabel, deviceNetworkId: args.deviceNetworkId == '' ? null : args.deviceNetworkId].each { key, value ->
                if (value != null && !(value instanceof String && value.trim())) throw new IllegalArgumentException("${key} must be a non-blank string (got: ${_describeValueForError(value)}). Nothing was created.")
            }
            return toolCreateVirtualDevice(args)
        case "delete":
            if (!args.deviceNetworkId) throw new IllegalArgumentException("deviceNetworkId is required for action='delete'. Use hub_list_devices(scope='owned') to find the DNI.")
            return toolDeleteVirtualDevice(args)
        default:
            throw new IllegalArgumentException("Unknown action '${action}'. Use 'create' or 'delete'.")
    }
}

// The hub's built-in virtual drivers: /device/drivers rows of type "sys" whose name starts "Virtual ".
// Read at call time only, never while listing tools.
private List _hubVirtualDrivers() {
    def catalog
    try {
        def txt = hubInternalGet('/device/drivers')
        catalog = txt ? new groovy.json.JsonSlurper().parseText(txt) : null
    } catch (Exception e) {
        throw new IllegalStateException("Could not read the hub's driver list to check deviceType: ${e.message}. Nothing was created.")
    }
    if (!(catalog instanceof Map) || !(catalog.drivers instanceof List)) {
        throw new IllegalStateException("The hub's driver list was unreadable, so deviceType could not be checked. Nothing was created.")
    }
    return catalog.drivers.findAll { it instanceof Map && it.type == 'sys' && it.name?.toString()?.startsWith('Virtual ') }
}

private Map resolveDriverSpec(args) {
    if (args.customDriver != null) {
        def cd = args.customDriver
        if (!(cd instanceof Map)) {
            throw new IllegalArgumentException("customDriver must be an object with 'namespace' and 'name' fields.")
        }
        def unknown = (cd.keySet().collect { it.toString() } - ['namespace', 'name']).sort()
        if (unknown) throw new IllegalArgumentException("customDriver has ${unknown.size() == 1 ? 'an unknown key' : 'unknown keys'}: ${unknown.join(', ')}. Valid keys: name, namespace.")
        // Coerce to String then trim so both numeric values (123) and whitespace-only strings ("  ")
        // are rejected cleanly rather than producing an opaque hub error downstream.
        def nsRaw   = cd.namespace
        def nameRaw = cd.name
        def nsTrimmed   = nsRaw   != null ? nsRaw.toString().trim()   : null
        def nameTrimmed = nameRaw != null ? nameRaw.toString().trim() : null
        if (!nsTrimmed || !nameTrimmed) {
            throw new IllegalArgumentException("customDriver requires both 'namespace' and 'name' fields. Both must be non-empty strings.")
        }
        return [namespace: nsTrimmed, typeName: nameTrimmed, displayType: "${nsTrimmed}:${nameTrimmed}"]
    } else {
        def deviceType = args.deviceType?.toString()?.trim()
        if (!deviceType) throw new IllegalArgumentException("deviceType is required")  // defensive; dispatch already validated
        def drivers = _hubVirtualDrivers()
        def match = drivers.find { it.name.toString() == deviceType }
        if (match == null) {
            def names = drivers.collect { it.name.toString() }.unique().sort()
            throw new IllegalArgumentException("Unsupported device type: '${deviceType}'. This hub's built-in virtual drivers: ${names.join(', ')}. Nothing was created.")
        }
        String ns = match.namespace?.toString() ?: "hubitat"
        return [namespace: ns, typeName: deviceType, displayType: deviceType]
    }
}

def toolCreateVirtualDevice(args) {
    requireDestructiveConfirm(args.confirm)

    def deviceLabel = args.deviceLabel
    def dni = args.deviceNetworkId

    def spec
    try {
        spec = resolveDriverSpec(args)
    } catch (IllegalStateException e) {
        return [success: false, error: e.message, note: "Retry; if it keeps failing, check that the hub answers with hub_get_info."]
    }
    def namespace   = spec.namespace
    def typeName    = spec.typeName
    def displayType = spec.displayType

    if (args.customDriver != null) {
        mcpLog("info", "device", "Creating virtual device with custom driver: namespace='${namespace}', name='${typeName}', label='${deviceLabel}', dni='${dni ?: "(auto-generate)"}'")
    } else {
        mcpLog("info", "device", "Creating virtual device: type='${typeName}', label='${deviceLabel}', dni='${dni ?: "(auto-generate)"}'")
    }

    // Child lifecycle identities establish ownership; device metadata is read through native HTTP.
    def childDevs = getChildDevices() ?: []

    // Auto-generate DNI if not provided, with uniqueness retry
    if (!dni) {
        def existingDnis = childDevs.collect { it.deviceNetworkId } as Set
        def attempts = 0
        while (attempts < 5) {
            def timestamp = Long.toString(now(), 16).toUpperCase()
            def rand = Integer.toString(new Random().nextInt(0xFFFF), 16).toUpperCase().padLeft(4, '0')
            dni = "mcp-virtual-${timestamp}-${rand}"
            if (!existingDnis.contains(dni)) break
            attempts++
            pauseExecution(1) // ensure different now() on retry
        }
    }

    // Validate DNI uniqueness against existing child devices
    def existingChild = childDevs.find { it.deviceNetworkId == dni }
    if (existingChild) {
        def nativeIdentity = _fetchDeviceFullJson(existingChild.id)?.device
        def existingLabel = nativeIdentity instanceof Map ? (nativeIdentity.label ?: nativeIdentity.name) : null
        throw new IllegalArgumentException("A device with network ID '${dni}' already exists: '${existingLabel ?: 'MCP-managed virtual device'}' (ID: ${existingChild.id})")
    }

    def newDevice = null
    // A customDriver the hub rejects is a bad argument and throws; a listed built-in driver that fails is a run-time failure.
    try {
        newDevice = addChildDevice(namespace, typeName, dni, null, [
            name: typeName,
            label: deviceLabel,
            isComponent: false
        ])
    } catch (Exception e) {
        mcpLog("error", "device", "Failed to create virtual device '${deviceLabel}' (${displayType}): ${e.class.simpleName}: ${e.message}")
        if (args.customDriver != null) {
            // Custom driver path: always surface the actionable hint regardless of how the hub phrased the error.
            throw new IllegalArgumentException("Failed to create virtual device with custom driver '${namespace}:${typeName}'. If the driver is not installed, use hub_list_drivers to verify the namespace and name match. (Hub reported: ${e.message})", e)
        }
        if (e.message?.contains("UnknownDeviceTypeException") || e.message?.contains("not found")) {
            return [success: false, error: "The hub lists '${typeName}' as a built-in driver but could not create it. (Hub reported: ${e.message})", note: "Check the driver on the hub's Drivers page."]
        }
        if (e.message?.contains("already exists") || e.message?.contains("unique")) {
            return [success: false, error: "A device with network ID '${dni}' already exists or conflicts with an existing device. (Hub reported: ${e.message})", note: "Pass another deviceNetworkId, or omit it to have one generated."]
        }
        return [success: false, outcomeUnknown: true, error: "Failed to create virtual device: ${e.message}", note: "Check hub_list_devices(scope='owned') before retrying."]
    }

    if (!newDevice) {
        return [success: false, outcomeUnknown: true, error: "Failed to create virtual device -- addChildDevice returned null. A device with DNI '${dni}' may have been partially registered.", note: "Check hub_list_devices(scope='owned') and the hub's Devices page before retrying with the same DNI."]
    }

    def deviceId = newDevice.id.toString()
    def warnings = []
    def dataChanges = []
    def dataErrors = []
    _applyNativeDeviceDataValues(deviceId, [mcpDriverNamespace: namespace], dataChanges, dataErrors)
    dataErrors.each { failure ->
        def warning = "mcpDriverNamespace: ${failure.error}".toString()
        warnings << warning
        mcpLog("warn", "device", "Device ${deviceId} was created, but ${warning}")
    }

    // The child already exists. Keep its identity even when the follow-up native read fails.
    def deviceInfo = [id: deviceId, deviceNetworkId: dni, driverNamespace: namespace,
        driverType: typeName, typeName: typeName]
    try {
        def fullJson = _fetchDeviceFullJson(deviceId)
        if (!(fullJson?.device instanceof Map) || !fullJson.device) {
            warnings << "Native device information could not be read from /device/fullJson/${deviceId}.".toString()
        } else {
            def summary = _getDeviceFromFullJson(deviceId, fullJson)
            deviceInfo.putAll([name: summary.name, label: summary.label,
                deviceNetworkId: fullJson.device.deviceNetworkId ?: dni,
                capabilities: summary.capabilities, commands: summary.commands.collect { it.name },
                attributes: summary.attributes.findAll { it.value != null }.collect { [name: it.name, value: it.value] }])
        }
    } catch (Exception ignored) {
        warnings << "Native device information could not be interpreted from /device/fullJson/${deviceId}.".toString()
    }

    mcpLog("info", "device", "Virtual device created: '${deviceLabel}' (ID: ${deviceId}, DNI: ${dni})")
    def result = [
        success: true,
        message: "Virtual device '${deviceLabel}' created successfully. It is now accessible via all MCP device tools (hub_call_device_command, hub_get_device, etc.) without needing to be added to the device selection list. It also appears in the Hubitat device list and can be shared with other apps like Maker API.",
        device: deviceInfo,
        tips: [
            "Use hub_call_device_command with deviceId '${deviceId}' to control this device",
            "The device is visible in Hubitat web UI under Devices for sharing with other apps",
            "To add it to Maker API: open Maker API app settings and select this device"
        ]
    ]
    if (warnings) {
        result.partialSuccess = true
        result.warnings = warnings
        result.message = "Virtual device '${deviceLabel}' was created, but its namespace persistence or native information could not be fully verified."
        result.note = "Inspect the existing device ID ${deviceId} (DNI '${dni}') with hub_get_device or the Hubitat UI. Do not recreate it to recover missing metadata."
    }
    return result


}

def toolDeleteVirtualDevice(args) {
    requireDestructiveConfirm(args.confirm)

    def dni = args.deviceNetworkId
    if (!dni) throw new IllegalArgumentException("deviceNetworkId is required")

    def childDevice = getChildDevices()?.find { it.deviceNetworkId == dni }
    if (!childDevice) {
        throw new IllegalArgumentException("No MCP-managed virtual device found with network ID '${dni}'. Use hub_list_devices(scope='owned') to see available devices.")
    }

    // In a closure for the server class's constant pool; see executeTool.
    return { wrapped ->
        def deviceId = childDevice.id.toString()
        // The registry proves ownership; native identity only supplies the display label.
        def fullJson = _fetchDeviceFullJson(deviceId)
        def deviceLabel = fullJson?.device?.label ?: fullJson?.device?.name ?: "MCP-managed virtual device"

        // Every app that uses a deleted device loses it, so a protected app refuses the delete.
        def protectedIds = _protectedAppIds().findAll { it != app?.id?.toString() }
        def dependents = _deleteDependents(deviceId, fullJson)
        boolean unchecked = !fullJson || dependents.platformLookup || dependents.appsUsingError || dependents.childrenUnread
        if (protectedIds) {
            def users = dependents.appsUsing.findAll { it.id?.toString() in protectedIds }
            if (users || unchecked) {
                return [success: false, deviceId: deviceId, deviceNetworkId: dni, deviceLabel: deviceLabel,
                    error: users ? "Device ${deviceId} is used by ${users.collect { "${stripAppConfigHtml(it.trueLabel ?: it.label ?: it.name)} (app ${it.id})" + (it.childDeviceId ? ", through child device ${it.childDeviceId}" : '') }.join(', ')}, on Protected apps; deleting it would change them. Nothing was deleted."
                        : "Could not check whether an app on Protected apps uses device ${deviceId}; nothing was deleted.",
                    note: users ? "Remove the device from those apps, or remove them from Protected apps on the MCP app's Advanced page."
                        : "Retry; if it keeps failing, delete the device on the hub's Devices page."]
            }
        }

        // What the delete takes the device out of; dashboards the hub made itself are not the user's.
        def appsUsing = dependents.appsUsing.findAll { it.id?.toString() != app?.id?.toString() && !it.notAddedByUser }
            .collect { [id: it.id?.toString(), label: stripAppConfigHtml(it.trueLabel ?: it.label ?: it.name)] + (it.childDeviceId ? [childDeviceId: it.childDeviceId] : [:]) }
        def warnings = appsUsing ? ["${appsUsing.size()} app(s) used the device (see appsUsing) and no longer reach it. The hub can keep it in their device pickers as missing: open the app with operation form, and clear a field's missingDevices with removeMissingDevices."] : []
        if (dependents.children) warnings << "The hub also deleted its ${dependents.children.size()} child device(s): ${dependents.children.collect { "${it.label} (${it.id})" }.join(', ')}."
        if (unchecked) warnings << "Could not check every app that used this device; one may have lost it."

        mcpLog("warn", "device", "DELETE VIRTUAL DEVICE: Deleting '${deviceLabel}' (ID: ${deviceId}, DNI: ${dni})")

        try {
            deleteChildDevice(dni)
        } catch (Exception e) {
            mcpLogError("device", "Failed to delete virtual device '${deviceLabel}' (DNI: ${dni})", e)
            return [success: false, deviceId: deviceId, deviceNetworkId: dni, deviceLabel: deviceLabel, error: "Failed to delete virtual device: ${e.message}", note: "Check hub_list_devices(scope='owned') before retrying."]
        }

        // Verify deletion
        def stillExists = getChildDevices()?.find { it.deviceNetworkId == dni }
        def verified = !stillExists

        mcpLog(verified ? "info" : "warn", "device", "Virtual device delete ${verified ? 'VERIFIED' : 'UNVERIFIED'}: '${deviceLabel}' (DNI: ${dni})")

        return [
            success: verified,
            deviceId: deviceId,
            deviceNetworkId: dni,
            deviceLabel: deviceLabel
        ] + (verified ? [message: "Virtual device '${deviceLabel}' (DNI: ${dni}) has been permanently deleted."] +
                (appsUsing ? [appsUsing: appsUsing] : [:]) + (warnings ? [warnings: warnings] : [:])
            : [error: "The delete was sent, but virtual device '${deviceLabel}' still exists.", note: "Check hub_list_devices(scope='owned') before retrying."])
    }.call(null)
}

def _getAllToolDefinitions_partVirtualDevices() {
    return [
        // Virtual Device Management
        [
            name: "hub_manage_virtual_device",
            description: """Create or delete MCP-managed virtual devices. Requires Write master + confirm; see hub_get_tool_guide(section='virtual_devices') for device types and response shapes.
[[FLAT_TRIM]]
action="create": provide EITHER deviceType (the name of a built-in Virtual driver on this hub, e.g. 'Virtual Switch'; an unknown name lists them) OR customDriver={namespace, name} (user-installed driver) -- exactly one -- plus deviceLabel; deviceNetworkId auto-generates when omitted. Discover custom-driver namespace+name via hub_read_apps_code(tool="hub_list_drivers").
action="delete": provide the target deviceNetworkId.
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    action: [type: "string", description: "Operation to perform", enum: ["create", "delete"]],
                    deviceType: [type: "string", description: "Built-in Virtual driver name for create, e.g. 'Virtual Switch'; mutually exclusive with customDriver."],
                    customDriver: [type: "object", description: "User-installed custom driver for create; mutually exclusive with deviceType.",
                        properties: [
                            namespace: [type: "string", description: "Driver namespace[[FLAT_TRIM]] (e.g., 'level99-vesync')[[/FLAT_TRIM]]."],
                            name: [type: "string", description: "Driver type name[[FLAT_TRIM]] as registered on the hub (e.g., 'Levoit Classic 200S Humidifier')[[/FLAT_TRIM]]."]
                        ],
                        required: ["namespace", "name"]
                    ],
                    deviceLabel: [type: "string", description: "Display label (required for create)"],
                    deviceNetworkId: [type: "string", description: "Device network ID; auto-generated on create when omitted, REQUIRED for delete[[FLAT_TRIM]] (find via hub_list_devices(scope='owned'))[[/FLAT_TRIM]]."],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true to confirm the operation."],
                    args: [type: "object"]
                ],
                required: ["action", "confirm"]
                // deviceType/customDriver XOR is enforced at runtime in toolManageVirtualDevice
                // (IllegalArgumentException -> isError validation result), NOT in the schema: this is an
                // action-discriminated tool and a top-level oneOf would also reject valid delete
                // calls (which carry neither field). Consistent with every other manage_* tool,
                // which enforce action-conditional args at runtime.
            ]
        ],
    ]
}

def _toolDisplayMeta_partVirtualDevices() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        hub_manage_virtual_device: [title: "Manage Virtual Device", summary: "Create or delete an MCP-managed virtual device."]
    ]
}
