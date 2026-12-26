# MCP protocol

Read this before changing the transport, request validation, protocol negotiation, continuation or the result envelope. The 2026-07-28 revision is implemented: extend what is there, do not re-derive it from the spec. Each rule below exists because the obvious "fix" breaks real clients.

## Two revisions on one endpoint

- The endpoint serves exactly two revisions: 2026-07-28 (modern) and 2025-11-25 (legacy). The era is decided by the value of the `MCP-Protocol-Version` header, never by whether it is present. Both revisions send the header on every request after the handshake; a 2025-11-25 client sends it without the `Mcp-Method` and `Mcp-Name` headers that only the modern revision defines, so treating presence as "modern" rejects every legacy client.
- Without a version header only the legacy `initialize` handshake is served. Every other request without a readable header is refused with HTTP 400 and `-32020`: a missing header never selects legacy execution. When the hub does not expose the header map at all, the same refusal applies.
- A 2025-11-25 header on a body whose `params._meta` declares a modern version is contradictory and is refused with `-32020`, so a malformed modern request cannot run as legacy. Any other `_meta` version on a legacy request is tolerated.
- On the legacy revision a batch still works. A notification is never header-validated and always answers `202`.
- Never pick an era, or downgrade a request, from the client's name or `clientInfo`.

## Modern request metadata

- Every modern request carries `params._meta` with `io.modelcontextprotocol/protocolVersion` (a string) and `io.modelcontextprotocol/clientCapabilities` (an object; `{}` is a valid declaration of none). A request missing either is refused before dispatch with HTTP 400 and `-32602`, continuation requests included. `io.modelcontextprotocol/clientInfo` is only a SHOULD and is not required.
- A `_meta` version that disagrees with the header is `-32020`.

## Rejections

- An unsupported version in the header is refused with HTTP 400 and `-32022` in both eras. `data.requested` and `data.supported` are both required: the client retries from `data.supported`.
- Modern requests only: `-32020` for a missing or non-matching `Mcp-Method`, for a missing or non-matching `Mcp-Name` on `tools/call` and `resources/read`, and for a body `_meta` version that disagrees with the header. A batch body is `-32600`, because the modern transport carries one message per POST.
- Header names compare case-insensitively and header values exactly. Decode a `=?base64?...?=` value before comparing.
- An unknown method on a modern request answers 404 with `-32601` still in the body. The body is what tells it apart from an old HTTP+SSE server's 404.
- Input validation and business-logic errors are tool results with `isError: true`. JSON-RPC `-32602` is kept for protocol errors: an unknown tool, a malformed `tools/call` envelope, missing request metadata, a `requestState` fault. `_isProtocolValidation` is the one list of thrown messages that stay on `-32602`.

## Continuation (modern)

- Every modern `tools/call` goes through `handleToolsCall`, for every tool, with no eligibility list. A new tool gets continuation without registering anywhere.
- `_budgetAwareTools()` is not a continuation list: it names the leaves whose own code pauses on the request clock (`__reqT0`), the only ones that receive it. A leaf missing from it still continues through its record; it just pauses on its own clock.
- A call runs in its own request and answers in one round trip. `InputRequiredResult` with `requestState` comes back only when work is still running at the request's time budget, when a leaf paused with work left (a remainder list or a checkpoint), or when a read's background fetch is still pending.
- Whether a call reads or writes comes from the read-only classification and the actual arguments (`_isActualWriteCall`). A write holds an in-memory record from its first slice: the write cap, duplicate rejoin and `recentWrites` all read it. Records live in the app class's memory only, never in `atomicState`: no tool call needs to survive a hub restart or code reload, and a reload makes a held `requestState` expire (`-32602`) rather than rejoin a dead record.
- Every call runs in the background (snapshot store for reads, detached worker for writes) while its request waits up to the budget, so no single hub step it cannot pause inside can outlast the relay. A call that finishes inside the budget still answers in one round trip. Measured on a C-7 against running in the request: one extra app execution, about 85 ms more per call over LAN and 60 to 85 ms over the cloud relay, and 40 to 80 ms more hub busy time; the full JVM e2e suite ran about 13% longer. A read does so only when its transport has a budget (the LAN's is 0 by default). `_mrtrRunsInRequest` names the calls that stay in their request: `hub_get_info`, `hub_get_logs` and `hub_report_issue`, which already fetch their hub data in a worker of their own (the first and last also report the request's own client and headers), and the exceptions below plus `hub_update_app` and the radio tools. A worker keeps its request's transport (`_isCloudRequest`) and fetches a nested background read inline, because it has no request to hand a pending fetch back to. The hub refuses to schedule a job once an app holds more than 75: a refused read or write slice then runs in its request, or in the server's own continuation when no client resumed the call.
- A leaf that pauses describes its remainder in its result; `_mrtrContinuation` turns that into the next slice's arguments and `_mrtrAggregateTerminal` merges the slices. A failed rule run is never re-queued: it may have run.
- A modern request never gets a mid-operation remainder or `in_progress` asking the model to send the rest: the server continues it. When a capacity limit, the slice cap, a lost record or an error ends the operation, the terminal result reports what ran and names what did not, so the model can decide whether to send a new call for only that part.
- Exceptions, which run in their request with no continuation: operations that reboot the hub, restart its radio stack or recompile or delete this server (a hub database restore, `hub_reboot`, `hub_shutdown`, firmware updates, a self-update, and every app code restore or app delete, because it can target this server). Driver, library and rule restores run in the background. `hub_update_package` keeps its own background deploy record.

## Legacy compatibility is frozen

- 2025-11-25 calls run through `handleToolsCallLegacy`. They never receive `resultType`, `input_required` or `requestState`; a `requestState` from a legacy client is refused.
- A few long legacy calls hand back their unfinished part for the model to send again (`in_progress`, `installsRemaining`, `remainingCommands`, `remainingRuleIds`). Most legacy calls have no such recovery: a call that outruns the relay loses its response.
- No new legacy continuation coverage or features. A legacy fix is made only for a reported bug that affects a user who cannot or will not move to a 2026-07-28 client.

## Result envelope

- `resultType: "complete"` is stamped only on modern requests. Legacy clients parse an empty result with a strict schema (the TypeScript SDK rejects unknown keys), so stamping it on a legacy `ping` reply turns every keepalive into a client-side error.
- The `io.modelcontextprotocol/serverInfo` `_meta` key is stamped on every result in both eras. `ttlMs` and `cacheScope` on `tools/list` are also sent in both eras.
- Both stamps are applied centrally in `jsonRpcResult`. A new handler gets them without code of its own.

## Negotiation

- `initialize` negotiates only 2025-11-25, whatever is requested: the 2026-07-28 revision removed the handshake, so a client that calls `initialize` is a legacy client and must not be given a modern version to cache.
- `server/discover` advertises both supported versions.

## Origin

- A present `Origin` is checked against identities the server knows for itself: the hub's LAN address, the Hubitat cloud host, loopback, and the additional origins setting. It is not compared with the request's own `Host`: in a DNS rebinding attack both name the attacker's domain, so that comparison passes the attacker.
- A mismatch is refused with HTTP 403 in both eras, as both revisions require. An absent `Origin` passes. Probed on a C-7: the LAN endpoint and the cloud relay both hand the client's `Origin` through unchanged, and the relay adds none when the client sends none.
- The e2e suite sends one foreign `Origin` to prove the 403 and none otherwise, so the test hub's reachability never depends on this code. The other cases are covered in `HandleMcpRequestDispatchSpec`.

## Reading headers on the hub

- Header names arrive with only the first character upper-cased (`Mcp-protocol-version`) and values arrive wrapped in a list. Read headers through `_requestHeader`, which handles both.
- When the header map cannot be read, `_requestHeader` returns null and never throws; the era gate then serves nothing but `initialize`.

## Tests

A protocol change answers to the conformance harness in [docs/testing.md](../testing.md#conformance-harness--official-mcp-tooling-as-the-referee): the vendored MCP schemas for both revisions and the official Python SDK client in both modes. Neither leg may skip.
