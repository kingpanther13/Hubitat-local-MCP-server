# Vendored official MCP JSON Schemas

These two files are **verbatim copies** of the Model Context Protocol's own published JSON
Schemas. They are the referee for `McpWireSchemaConformanceSpec`, which validates real rendered
wire responses from the dispatch harness against them — so a conformance verdict comes from the
spec authors' schema rather than from this repo's reading of the spec prose.

They are vendored (not fetched) so **the Spock suite needs no network**: CI, the Groovy 2.5
lane, and a local `./gradlew test` all validate against these bytes.

## What's here

| Path | Upstream path | Dialect | Covers |
|---|---|---|---|
| `2025-11-25/schema.json` | `schema/2025-11-25/schema.json` | 2020-12 | The legacy era (the one legacy revision the server serves) — `initialize`, `ping`/`EmptyResult`, legacy `tools/list` + `tools/call`, resources, the JSON-RPC envelopes |
| `2026-07-28/schema.json` | `schema/2026-07-28/schema.json` | 2020-12 | The final 2026-07-28 revision — `server/discover`/`DiscoverResult`, `resultType`, the `ttlMs`/`cacheScope` cache hints, and the `-32020` / `-32022` error envelopes |

The directory names mirror upstream's published revision directories. The modern schema is pinned
to the immutable `2026-07-28` tag rather than following the moving `schema/draft/` document.

## Provenance

Source repository: <https://github.com/modelcontextprotocol/modelcontextprotocol>

### `2025-11-25/schema.json`

- URL: <https://raw.githubusercontent.com/modelcontextprotocol/modelcontextprotocol/c4c367f9f58296a7053f5c78a52fd02bfbb56a49/schema/2025-11-25/schema.json>
- Last upstream commit touching the file: `c4c367f9f58296a7053f5c78a52fd02bfbb56a49` (2026-07-27, *"schema: fix 2025-11-25 NumberSchema min/max/default to number in generated JSON"*)
- Retrieved: 2026-12-17
- 174323 bytes, `sha256 268a5f82ba70fd7e4b6dc4aa1e64f116f74b4d0edcb69dc046829c79dd4e97e7`
- Declares `"$schema": "https://json-schema.org/draft/2020-12/schema"`; internal refs are `#/$defs/…`

### `2026-07-28/schema.json`

- URL: <https://raw.githubusercontent.com/modelcontextprotocol/modelcontextprotocol/2026-07-28/schema/2026-07-28/schema.json>
- Final upstream tag commit: `5f5440bb26a62e2cf3440b92da5a667efa03b267` (2026-07-28, *"Merge pull request #3158 from modelcontextprotocol/claude/subscriptions-listen-envelope"*)
- Retrieved: 2026-08-11
- 185437 bytes, `sha256 6995b6ed8d0c9ac6e24a186b2de718ef6801de46393ecd911663942c9a36fcd6`
- Declares `"$schema": "https://json-schema.org/draft/2020-12/schema"`; internal refs are `#/$defs/…`

`.gitattributes` marks this directory `-text`, so the bytes above survive a checkout on any
platform (`core.autocrlf=true` would otherwise rewrite the newlines and invalidate the hashes).

**The byte counts and hashes above are ENFORCED, not documentation.** `python tests/sandbox_lint.py`
(rule `MCP_SCHEMA_PROVENANCE`, run by the `sandbox-lint` CI workflow) re-hashes both files and fails
on any drift in either direction — an edited schema, a refreshed file whose provenance wasn't
re-recorded, or a re-recorded hash with no matching file. It also fails on a schema vendored here
with no provenance section at all. So a loosened or half-refreshed schema can't quietly weaken every
`McpWireSchemaConformanceSpec` verdict.

## Refreshing

Published revision schemas are immutable; add or replace a versioned file only when adopting a
new MCP revision.
From the repo root:

```bash
curl -sSfo src/test/resources/mcp-schema/2025-11-25/schema.json \
  https://raw.githubusercontent.com/modelcontextprotocol/modelcontextprotocol/c4c367f9f58296a7053f5c78a52fd02bfbb56a49/schema/2025-11-25/schema.json
curl -sSfo src/test/resources/mcp-schema/2026-07-28/schema.json \
  https://raw.githubusercontent.com/modelcontextprotocol/modelcontextprotocol/2026-07-28/schema/2026-07-28/schema.json
```

Then re-record provenance in this file — the commit SHA, date, byte count, and hash — and re-run
both the lint (which fails until the recorded hash matches the new bytes) and the suite:

```bash
# commit SHA + date the file was last changed upstream
gh api "repos/modelcontextprotocol/modelcontextprotocol/commits?path=schema/2026-07-28/schema.json&sha=2026-07-28&per_page=1" \
  --jq '.[0] | {sha, date: .commit.committer.date, msg: (.commit.message | split("\n")[0])}'
# byte count + hash
python -c "import hashlib,sys; b=open(sys.argv[1],'rb').read(); print(len(b), hashlib.sha256(b).hexdigest())" \
  src/test/resources/mcp-schema/2026-07-28/schema.json

python tests/sandbox_lint.py                                       # enforces the recorded hashes
./gradlew test --tests "server.McpWireSchemaConformanceSpec"
```

A refresh that turns the spec red is the harness doing its job: either the revision changed a
shape this server emits, or a field this server relies on moved. Fix the server, don't loosen the
schema — these files are never edited by hand.

## How the specs use them

The MCP schemas are single documents keyed by type name, with **no root schema**: each file has
only `$schema` + `$defs`. `McpSchemaValidator`
therefore splices a tiny wrapper document whose root is a `$ref` at the requested type and whose
body is the vendored definitions map verbatim:

```json
{ "$schema": "…", "$ref": "#/$defs/InitializeResult", "$defs": { … } }
```

Every reference stays an internal JSON pointer, so nothing is resolved over the network. The
validator also builds a **strict** variant that sets `additionalProperties: false` on one named
definition — used to reproduce the MCP TypeScript SDK's `EmptyResultSchema` (`ResultSchema.strict()`),
which rejects unknown keys and is what made a stray `resultType` on a legacy `ping` a client-side
protocol error. The published schema can't express that on its own: its `Result` carries
`additionalProperties: {}` and accepts anything.
