# MCP protocol

Read this before changing the transport, request validation, protocol negotiation or the result envelope. The 2026-07-28 revision is implemented: extend what is there, do not re-derive it from the spec. Each rule below exists because the obvious "fix" breaks real clients.

## Two eras on one endpoint

- The endpoint serves legacy clients (2025-11-25 and older) and modern clients (2026-07-28 and newer). The era is decided by the value of the `MCP-Protocol-Version` header, never by whether the header is present. That header has been required since 2025-06-18, so legacy clients send it too, without the `Mcp-Method` and `Mcp-Name` headers that only the modern revision defines. Treating presence as "modern" rejects every current production client.
- A request with no version header is read as a pre-2025-06-18 client, which the spec permits.
- On a legacy revision, batch requests still work, and a protocol version in `params._meta` is tolerated whatever its value. Rejecting it with a modern error would tell a client that supports both eras not to fall back to `initialize`.
- A notification is never header-validated and always answers `202`.

## Rejections

- An unsupported version in the header is refused with HTTP 400 and `-32022` in both eras. `data.requested` and `data.supported` are both required: the client retries from `data.supported`.
- Modern requests only: `-32020` for a missing or non-matching `Mcp-Method`, for a missing or non-matching `Mcp-Name` on `tools/call` and `resources/read`, and for a body `_meta` version that disagrees with the header. A batch body is `-32600`, because the modern transport carries one message per POST.
- Header names compare case-insensitively and header values exactly. Decode a `=?base64?...?=` value before comparing.
- An unknown method on a modern request answers 404 with `-32601` still in the body. The body is what tells it apart from an old HTTP+SSE server's 404.
- Input validation and business-logic errors are tool results with `isError: true`. JSON-RPC `-32602` is kept for protocol errors: an unknown tool, a malformed `tools/call` envelope, a `requestState` fault. `_isProtocolValidation` is the one list of thrown messages that stay on `-32602`.

## Result envelope

- `resultType: "complete"` is stamped only on modern requests. Legacy clients parse an empty result with a strict schema (the TypeScript SDK rejects unknown keys), so stamping it on a legacy `ping` reply turns every keepalive into a client-side error.
- The `io.modelcontextprotocol/serverInfo` `_meta` key is stamped on every result in both eras, because `_meta` is in every revision's schema. `ttlMs` and `cacheScope` on `tools/list` are also sent in both eras.
- Both stamps are applied centrally in `jsonRpcResult`. A new handler gets them without code of its own.

## Negotiation

- `initialize` never returns a modern version. The 2026-07-28 revision removed the handshake, so a client that calls `initialize` is a legacy client and must not be given a modern version to cache. A request for 2026-07-28 through `initialize` negotiates down like any unknown value.
- `server/discover` advertises every supported version, legacy ones included. Nothing on this server needs the handshake, so a client that picks a legacy version from that list is served correctly.

## Origin

- A present `Origin` is checked against identities the server knows for itself: the hub's LAN address, the Hubitat cloud host, loopback, and the additional origins setting. It is not compared with the request's own `Host`: in a DNS rebinding attack both name the attacker's domain, so that comparison passes the attacker.
- A mismatch is logged and the request is served unless origin enforcement is switched on. This is a stated deviation from the spec. The endpoint authenticates by a per-install token in the URL, which a rebound page does not have, and enforcing by default would break working reverse-proxy setups.
- The e2e suite sends no `Origin`, so the test hub's reachability never depends on this code. Both modes are covered in `HandleMcpRequestDispatchSpec`.

## Reading headers on the hub

- Header names arrive with only the first character upper-cased (`Mcp-protocol-version`) and values arrive wrapped in a list. Read headers through `_requestHeader`, which handles both.
- When the header map cannot be read, treat the request as legacy. Never throw.

## Tests

A protocol change answers to the conformance harness in [docs/testing.md](../testing.md#conformance-harness--official-mcp-tooling-as-the-referee): the vendored MCP schemas and the official Python SDK client. Neither leg may skip.
