# Permissions

Read this before adding a tool, changing how a tool is classified, or touching any code that decides whether a call is allowed. The gate code is in `executeTool()` and the helpers it calls; this page holds the decisions that code does not explain.

## Rules

- Every leaf tool falls under exactly one master: Read or Write. A tool's side is declared in its domain library's `_readOnlyToolNames_part<Name>` chunk. A tool that is not listed is treated as a destructive write, which is the cautious default. Some calls are reads by their arguments and fall under the Read master although the tool is a write: `hub_set_rule` with `operation: "read"` (`_isRuleReadCall`), `hub_call_device_replace` with `listOptions` (`_isDeviceReplaceOptionsOnlyCall`), `hub_call_device_swap` with `review` (`_isDeviceSwapReviewCall`), and `hub_create_device` with `mqttRead` (`_isDeviceReadShapedCall`, in the devices library). Add a new exception of that kind to those helpers, not to a tool body.
- The masters are enforced at the top of `executeTool()`. On a modern request a write is also checked by `_mrtrValidateAccess` before it starts, and every continued call again before each later slice or server-side continuation, because some of those paths never reach `executeTool()`; a read's first slice runs through `executeTool()`. Both take the master and the key exemptions from `_callGate`, so a call is gated the same in both protocol eras. A tool body does not check the masters itself. Gateways are not classified: each sub-tool is gated when the gateway re-enters `executeTool()`.
- Only an explicit `false` turns a master off. Unset means on.
- The master gate answers before argument validation, so a hidden tool does not reveal its parameters through a validation error. Keep that order.
- Destructive and sensitive writes also call `requireDestructiveConfirm(confirm)`: `confirm=true` plus a hub backup in the last 24 hours. This is separate from the Write master.
- Per-tool overrides, per-gateway overrides and per-client tokens can only deny. Nothing below the masters re-enables a tool.
- `getHiddenToolNames()` is the one source for what is hidden. The catalog and tool search both read it. A new surface that lists or finds tools reads it too, so the surfaces cannot disagree.
- The legacy rule engine's tools are the exception: while both its toggles are off (`_legacyEngineShown()`), they are not in the catalog at all and a call to one is answered as an unknown tool.
- A disabled tool returns its own error text, different from the master-off text, and stays documented in the tool guide.
- Annotations are hints for the client, not a control. Safety comes from the masters and the confirm check.
- In the MCP server, Developer Mode is changed only from the hub UI, never through one of the server's tools. That protects the owner from a lockout. The test-hub watchdog is separate tooling that users never install; e2e setup uses it to switch Developer Mode on, and what the watchdog can do says nothing about what the server allows.
- Gateway mode changes how tools are listed, not whether they are allowed.

## Per-client tokens

- A client token's tool list, Read and Write switches and local or cloud switches apply on top of everything above. The main token, the hub UI and scheduled runs keep full behaviour.
- Self-administration, the Developer Mode deploy and the code-management tools stay main-token only (`_ungrantableToolNames()`), and so does `hub_set_native_app(operation='set_type')`, which changes the code an app runs.
- `hub_set_native_app(operation='config')` with `enabled:false` deletes the room's app, so it also needs `hub_delete_native_app` to be allowed, by the per-tool overrides and by the client token. `hub_restore_backup` does not: it deletes a rule or app only after its restored copy has replaced it.
- A client token may not target the MCP app itself with an app tool, and its results are always token-redacted and credential-redacted whatever the settings say.
- The hub caches token checks for 60 seconds and revoking or rotating a token does not clear that cache, so a retired token is refused by its hash. Keep that check when changing token handling.
- The client id travels with continuations and cursors, so neither crosses clients.
- The e2e test for the token lifecycle is registered on the ephemeral lane only, because it holds a live token that only that lane scrubs from its logs.
