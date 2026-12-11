# Tool design

Rules for every MCP tool added or renamed. `AGENTS.md` carries the short form; this chapter carries the detail and the reasons.


These rules apply to every MCP tool added or renamed. Cached MCP clients refresh their tool list on update — no deprecation aliases are shipped.

## Tool naming

- **Universal service prefix.** Every MCP tool name begins with `hub_`. Anthropic's verified guidance: prefix-namespacing tools by service has "non-trivial effects on our tool-use evaluations" — *writing-tools-for-agents* (2025-09-11). Example: `hub_list_devices`, `hub_create_room`, `hub_call_device_command`.
- **Verb-noun order.** After the `hub_` prefix, the name reads verb-noun. Verbs are drawn from the strict vocabulary table below. Nouns are the most natural English for the entity in context (drop redundant qualifiers — e.g., `rule` is preferred over `rm_rule` where context disambiguates).
- **Gateway verbs — `manage_` (write-bearing) and `read_` (pure-read).** A gateway's verb encodes whether it can mutate. **`manage_`** names any gateway that contains at least one write tool, whether mixed read+write or write-only (e.g., `hub_manage_rooms`, `hub_manage_code`, `hub_manage_destructive_ops`). **`read_`** names a gateway whose every sub-tool is read-only (e.g., `hub_read_apps_code`, `hub_read_diagnostics`). This lets an AI consumer enable the `hub_read_*` gateways for safe read-only access while gating every write-bearing `hub_manage_*` gateway behind a write permission. `manage_` MAY also be used by a **flat-only tool** — one that never sits behind any gateway and is always kept top-level on `tools/list` — even though it is not itself a gateway. The canonical case is a flat tool that action-dispatches a small set (≤4) of verbs on a single noun (current example: `hub_manage_virtual_device` with `action: "create"/"delete"`). Don't introduce more flat `manage_` tools without explicit maintainer sign-off. A gateway `read_` prefix is distinct from the file-manager **leaf** tools `hub_read_file`/`hub_write_file` (see the verb table) — those keep their own `read`/`write` verbs; the noun (`file` vs a gateway domain) disambiguates.
- **Multi-gateway membership.** A tool MAY appear under more than one gateway when both gateway domains apply.
- **Gateway read/write split.** A read-only tool MUST be reachable from a `hub_read_*` gateway (or be a flat top-level tool) — it may never be unique to a `hub_manage_*` gateway. A `hub_manage_*` gateway MAY be mixed (carry its read tools too, for workflow cohesion) as long as those reads are *also* surfaced in a `hub_read_*` gateway via multi-gateway membership (same tool listed in both; no code duplication). This guarantees an AI consumer can reach every read through a pure-read surface while disabling every write-bearing `manage_` gateway. Pure-read gateways enable cleaner per-gateway disable in LLM client settings and clearer mental models for AI consumers.
- **Hard rename, no aliases.** Non-conforming tools are renamed in lockstep when the convention requires it. The expectation: MCP clients refresh their cached tool list on server update. No deprecation aliases are shipped.

## Verb vocabulary

Tools use exactly one verb from the table below. The table is the canonical list — `write` (file-manager leaf tools), `report` (locked to one tool), and `reboot`/`shutdown` (destructive-ops domain) are narrow exceptions to the otherwise-general verb vocabulary. `read` is dual-purpose: the file-manager leaf verb (`hub_read_file`) AND the verb for pure-read **gateways** (`hub_read_*`). `manage` is the verb for write-bearing gateways (see Tool naming).

| Verb | Semantic | Folds in |
|---|---|---|
| `list` | Plural read, returns array of summaries | — |
| `get` | Singular read OR diagnostic verdict | `find`, `check`, `validate` |
| `search` | Read with query, returns ranked array | — |
| `test` | Dry-run with no side effects | — |
| `create` | Write that produces a new entity | `install` |
| `update` | Write that mutates one or more existing fields in place (PATCH-like) | `rename` |
| `delete` | Write that destroys an entity (no ID = delete all) | `clear`, `remove` |
| `set` | Write that assigns a value/state (`set_X_<attr>`) or replaces an entity wholesale (`set_X`, PUT-like) | `pause`, `resume`, `enable`, `disable`, `lock`, `unlock`, `mute`, `unmute`, `start`, `stop`, `open`, `close`, `assign`, `unassign` |
| `call` | Invoke a method / service / dispatch / device command | `send`, `dispatch`, `invoke`, `request`, `evaluate`, `run`, `force`; also `pause`/`resume`/`start`/`stop` as actions of a `call` tool when they dispatch runtime commands (`hub_call_rule`) |
| `manage` | Action-dispatch gateway that contains writes (mixed read+write or write-only), plus flat-only top-level tools (see Tool naming) | — |
| `restore` | Re-apply a prior backup | — |
| `import` / `export` | Round-trip serialization counterpart | — |
| `clone` | Duplicate an existing entity | — |
| `read` / `write` | File-manager **leaf** tools (`hub_read_file`, `hub_write_file`) — narrow exception. `read` is ALSO the verb for pure-read **gateways** (`hub_read_*`, every sub-tool read-only); the noun disambiguates a gateway domain from the `file` leaf | — |
| `report` | LOCKED to `hub_report_issue` only | — |
| `reboot` / `shutdown` | EXCEPTIONS — destructive-ops gateway only | — |

**Don't introduce new verbs without a justification stronger than "I felt like it."** If an existing verb fits, use it. The `set` vs `update` distinction is intentional: `set_X_<attr>` assigns one specific value or state; `set_X` replaces wholesale; `update_X` mutates a subset of fields in place. Author judgement applies per-tool.

Rule-engine action subtypes (`cancelTimers`, `cancelDelay`, etc. inside native rule documents and `custom_*` arguments) are separate from MCP tool names and not constrained by this vocabulary.

## Parameter naming

Parameters are camelCase, matching the hub's own MCP tools (`ruleId`, `appId`, `deviceId`); acronyms count as words (`importUrl`, `nodeDsk`). This covers keys inside an object argument that this server defines (a form step's `expectPage`, `hub_set_native_app`'s `args.appType`), but not hub wire names passed through verbatim. `ToolParameterNamingSpec` fails on a snake_case property in any tool's input schema or in the `args` schemas of `hub_set_rule` / `hub_set_native_app`. It cannot see the keys of an object argument declared without `properties` and checked by a key list in code (`oauth`, `pingDevice`, `local_backup_keys`'s `securityKeys`, `linkTest`, `cc`, `batch`), so name those by hand and refuse unknown keys there. Tool result keys are camelCase too, with no aliases; `ToolResultKeyNamingSpec` fails on a snake_case (or kebab or PascalCase) key the server or a library writes (hub wire names, tool and section names, and enum values excepted).

Name parameters unambiguously. `deviceId`, not `id`. `userId`, not `user`. Where the parameter takes a complex value, name the parameter after what it semantically IS, not how it's wired. Anthropic's verified guidance: *"instead of a parameter named user, try a parameter named user_id"* — *writing-tools-for-agents* (the guidance is about unambiguous names, not case).

## Tool consolidation guidelines

1. **Verb-pair tools.** Two tools doing opposite state mutations on the same noun (enable/disable, pause/resume, lock/unlock, mute/unmute, start/stop, open/close) → merge into a single `set_<noun>_<attribute>` tool. Name the merged tool after the boolean/enum attribute being toggled, NOT after one of the two verbs (so `hub_set_app_disabled`, not `hub_set_app_state` — the latter reads as a generic edit). Use boolean when binary; enum only when 3+ states or values aren't naturally true/false. History: `pause_rm_rule` + `resume_rm_rule` became `hub_set_rule_paused`, which was later folded into `hub_call_rule` as its `pause`/`resume` actions (item 2).
2. **Flat multi-action tools.** A flat tool with an action enum is allowed ONLY when (a) actions share a noun, (b) action set is ≤4 verbs, and (c) a full `manage_` gateway would be overkill. Outside that, prefer separate tools or a real gateway. Concrete: `hub_manage_virtual_device` with `action: "create"/"delete"` fits. One maintainer-approved exception to the cap: `hub_call_rule` carries five actions (`actions`, `stop`, `start`, `pause`, `resume`), all runtime commands dispatched to one rule.
3. **Tools always called in sequence.** If callers always invoke A then B with no useful intermediate point, merge them. Anthropic's verified guidance: `get_customer_context` over three separate lookups; `schedule_event` over `list_users` + `list_events` + `create_event` — *writing-tools-for-agents*.
4. **Overlapping noun + return shape.** Tools that only differ in a filter or projection should merge with an optional parameter. Recent example: PR #208 proposes a 103→95 tool reduction along these lines.
5. **Single-action edge verbs.** Don't add a new verb for a single-action tool when an existing verb fits. `clear`/`remove` fold into `delete`; `rename` into `update`; `run`/`force` into `call`; `install` into `create`.
6. **Anti-consolidation guardrails.** Don't merge tools whose error modes, safety gates, or payload shapes are fundamentally different (a write tool that demands `confirm`+backup with a no-confirm read tool). Don't merge a time-critical tool with one whose schema would inflate context on every call. When in doubt, leave them separate.

## Annotations — all four hints, every new tool

Every new MCP tool MUST set all four annotation hints explicitly:

- `readOnlyHint` — true if no environment modification.
- `destructiveHint` — true if the change is destructive / irreversible.
- `idempotentHint` — true if safe to retry with identical args.
- `openWorldHint` — true if the tool reaches beyond the hub to the open internet (GitHub fetches, bundle-URL downloads, importUrl source modes). The hub, its devices, and its radios are the closed-world system.

Emission policy: `readOnlyHint`, `idempotentHint`, and `openWorldHint` are ALWAYS emitted; `destructiveHint` is emitted on every write and deliberately omitted on reads (per the MCP spec it is only meaningful when `readOnlyHint=false` — the omission is spec-pinned by `McpToolAnnotationsSpec`). All derive centrally in `annotationsForLeaf`/`annotationsForGateway` from `getReadOnlyToolNames()` plus `getIdempotentToolNames()` (every read plus the retry-safe writes in `getIdempotentWriteToolNames()`; optional telemetry side effects of reads are by maintainer decision not writes) and `getOpenWorldToolNames()` — those getters are AGGREGATORS: a tool's membership is declared in its domain library's `_readOnlyToolNames_part<Name>` / `_idempotentWriteToolNames_part<Name>` / `_openWorldToolNames_part<Name>` chunk (see [library-modules.md](library-modules.md)), so classifying a new tool means editing its library file, not the main file. An unlisted tool falls to write+destructive and non-idempotent (the cautious side); for `openWorldHint` the unlisted default is closed-world — an accuracy statement (the hub and its devices ARE the system), not caution, and since the MCP default for an *omitted* `openWorldHint` is true the key is always emitted explicitly. The symmetric idempotency snapshot and the open-world exact-set test in `McpToolAnnotationsSpec` force every classification through code review. Source: MCP blog *Tool Annotations as Risk Vocabulary* (2026-03-16). PR #202 (merged 2026-05-19) shipped the readOnlyHint/destructiveHint pair; idempotentHint + openWorldHint completed the surface via issue #238.

**Annotations are UX/risk hints, NOT a security boundary.** The MCP blog is explicit: *"They don't make the model resist prompt injection… annotations alone are not a control."* Safety in this project still requires the universal Read / Write master gates and `confirm` parameter checks. Annotations are advisory metadata to the client, nothing more. The annotation is the *declaration* of a tool's read/write nature; the masters are the *enforcement* of it (see Permission model below).

## Display metadata — friendly title + menu summary, every new tool MUST add one

Every leaf tool AND every gateway MUST have a display-meta entry — for a leaf tool it lives in its domain library's `_toolDisplayMeta_part<Name>()` chunk; gateway entries live in the `getToolDisplayMeta()` aggregator remainder in the main file. Each entry: a Title-Case `title` (emitted on the wire as MCP `annotations.title` — the friendly name that clients honoring the field, claude.ai among them, render instead of the bare name; also fed into the BM25 search corpus) and a one-sentence `summary` (≤140 chars, single line, ends with a period — rendered only in the Advanced per-tool overrides menu, never sent to the LLM). A PR that adds, renames, or removes a tool or gateway MUST update the map in the same PR — this is as mandatory as the annotation hints above, and `ToolDisplayMetaSpec`'s completeness, title-uniqueness, and shape guards fail the build if it is skipped.

## Tool descriptions

- **First line:** concise summary of what the tool does. Tool descriptions are what the LLM reads when deciding whether to call this tool; the first line is what gets noticed.
- **Body:** usage guidance — when/how to use the tool, performance notes, pagination guidance, behavioural expectations.
- **Write tools:** safety warning + mandatory pre-flight checklist directly in the description (already required; reaffirmed).
- **Make implicit context explicit.** Terminology quirks, query-language constraints, resource relationships — write them in. Anthropic: *"Even small refinements to tool descriptions can yield dramatic improvements."*
- **Semantic names beat opaque UUIDs.** Where a tool returns an identifier, prefer human-meaningful names over raw UUIDs; if a technical ID is needed for chaining, expose both name AND id. Anthropic: *"resolving arbitrary alphanumeric UUIDs to more semantically meaningful and interpretable language… significantly improves Claude's precision in retrieval tasks by reducing hallucinations."*
- **Length: match it to complexity; detailed ≠ verbose.** Anthropic: at least 3-4 sentences for a complex tool, more if it genuinely needs it; a simple tool needs only 1-2. Tool defs are re-sent to the model every turn, so cut redundancy and padding — but NEVER drop load-bearing content (purpose, scope, critical parameter formats, safety, behavioural quirks) to save bytes; defer it via `[[FLAT_TRIM]]` + the served guide instead (see below). Source: Anthropic *define-tools* (*"at least 3-4 sentences… more if complex"*).
- **Flat-mode size vs gateway-mode richness — `[[FLAT_TRIM]]` + the served guide.** The flat `tools/list` catalog has a hard ~124KB hub cap (over it, `useGateways=false` clients see ZERO tools); gateway mode has no per-tool budget. So wrap advanced/optional detail — large nested sub-schemas, exhaustive capability tables, deep parameter semantics, long worked examples — in `[[FLAT_TRIM]]…[[/FLAT_TRIM]]`: it is STRIPPED from the flat catalog (keeps flat small) but KEPT in gateway mode (so the tool stays BP-rich where there is room). **A flat-mode LLM cannot see FLAT_TRIM'd content and cannot switch modes, so the SAME content MUST also live in the served `getToolGuideSections()` guide, reachable via `hub_get_tool_guide` — FLAT_TRIM without a guide home is a reachability bug.** `TOOL_GUIDE.md` is generated from those served sections by `tools/build-tool-guide.py` — edit the served text and regenerate; never edit `TOOL_GUIDE.md` by hand (sandbox lint fails when it is stale). Keep flat-visible (un-wrapped) only the basic-call essentials: purpose, required-param meaning, critical formats, and safety/confirm warnings.
- **Cut genuine verbosity and duplication everywhere.** A fact restated across the description AND a parameter, prose that re-lists a value set already in the schema `enum`, a redundant second example, filler/hedging — delete it (this shrinks BOTH modes and improves BP). Distinct from FLAT_TRIM, which DEFERS load-bearing detail rather than deleting it.
- **Examples: not stuffed in the description body.** Put a concrete format example in the relevant *parameter's* description (e.g. `"…e.g. 2026-02-04T14:00"`); route full worked examples to the served guide / `[[FLAT_TRIM]]`. (`input_examples` is the spec-native home but is incompatible with the Tool Search Tool, so gateway/deferred tools keep example content in description/param text.) Source: Anthropic *advanced-tool-use* (2025-11-24).
- **No issue/PR numbers in text the server serves.** Tool and parameter descriptions, schema text, served guide sections, error/`note` text and response fields are read by the model or the end user, who cannot follow `#N` — state the behaviour itself. Issue/PR references belong on the developer side: code comments, tests, repo docs (including this file), commit messages and PR bodies.
- **Deferred/gateway tools are also a retrieval surface.** The `tools/list` name + description + parameter descriptions feed the BM25 tool-search index, so include semantic keywords matching how users phrase the task — not just mechanics. Source: Anthropic *tool-search-tool* (matches this repo's gateway / `hub_search_tools` retrieval model).

## Schema design

- `inputSchema` root is `type: "object"` with `properties` (existing rule; reaffirmed).
- Use `enum` to constrain allowed values where there is a fixed set. Reduces invalid-arg errors and gives the LLM a usable hint.
- The `required` array is present only when there ARE required parameters; absent for fully-optional tools (existing rule; reaffirmed).
- **`outputSchema` and `structuredContent` are not used.** Return tool results as JSON text in `content`; do not add output-schema declarations or an opt-in publication setting.

## Error contracts

- **Validation errors** (caller-recoverable, bad args): throw `IllegalArgumentException`. `handleToolsCall` catches it and returns a tool result with `isError: true` whose `error` text is the message plus the reactive guide pointer. This follows the 2026-07-28 tools page, which classes input validation and business-logic errors as tool execution errors (`isError: true`) that clients SHOULD show the model, and reserves JSON-RPC `-32602` for protocol errors (unknown tool, malformed `tools/call` envelope, `requestState` faults) that clients only MAY show. `_isProtocolValidation` is the single list of thrown leaf messages that stay on `-32602`; envelope faults that never throw (a missing tool name, non-object arguments, a `resources/read` without `uri`) call `jsonRpcError` directly. **A validation throw MUST fire before any side effect** — callers may correct and retry a validation result, so a tool that mutates state and then throws `IllegalArgumentException` would expose that work to a double-run.
- **Runtime errors** (operation tried and failed for non-arg reasons): return `[success: false, error: <human-readable>, note: <actionable guidance>]`. Don't throw — the AI needs a structured error. `_renderToolResult` sends every result whose top-level `success` is `false` with `isError: true`, because the 2026-07-28 tools page classes API failures and business-logic errors as tool execution errors; a tool need not set `isError` itself.
- **`isError: true` envelope** for tool-execution errors per the 2026-07-28 tools page. Thrown tool errors have carried it since v0.7.7 (see SKILL.md § Version Management for the adoption note); returned `success: false` results follow the same rule.
- **Specific, actionable, recovery-oriented error text.** Tell the model how to recover. Anthropic recommends steering truncation errors toward recovery strategies like *"many small and targeted searches instead of a single, broad search."*
- **Point error/recovery text at `get_tool_guide`.** When a tool has a `get_tool_guide` section, its `note` / error text SHOULD reference it (e.g. *"…see `hub_get_tool_guide(section='X')` for the full reference"*). Many agents skip the guide otherwise — an in-context error pointer is an extra nudge to actually consult it, and it lets the live description stay lean without losing the deep reference.

## Pagination & response-size discipline

- Tools that can return long lists MUST support the project's universal cursor convention (`cursor` / `nextCursor`), unless the response naturally fits within the 99,000-byte `tools/call` result cap. Current cursor-paginated tools are listed in `TOOL_GUIDE.md`.
- For tools where a "concise" vs "detailed" payload distinction is useful, support a `responseFormat` enum or equivalent. Anthropic's worked example reduced a response from 206 tokens to 72 just by adding the enum.
- The universal 99,000-byte result-size guard (`_responseSizeLimitBytes()`, the same on the LAN and the cloud relay) remains the backstop — it is NOT a substitute for in-tool filtering, pagination, or projection.

## Sources

All rules above cite verified sources. The MCP specification source below was re-checked against the 2026-07-28 final release.

- Anthropic — *Writing effective tools for agents* — anthropic.com/engineering/writing-tools-for-agents (2025-09-11).
- Anthropic — *Code execution with MCP* — anthropic.com/engineering/code-execution-with-mcp (2025-11-04).
- Anthropic — *Advanced tool use* — anthropic.com/engineering/advanced-tool-use (2025-11-24).
- MCP Specification 2025-06-18 — `/server/tools` and `/client/elicitation` — modelcontextprotocol.io/specification/2025-06-18/.
- MCP Blog — *Tool Annotations as Risk Vocabulary* — blog.modelcontextprotocol.io/posts/2026-03-16-tool-annotations/ (2026-03-16).
- OpenAI — *Function calling guide* — developers.openai.com/api/docs/guides/function-calling.
- Cloudflare — *Code Mode* — blog.cloudflare.com/code-mode-mcp/ (2026-02-20).
- FastMCP — gofastmcp.com/servers/tools (v3 docs). **Peer reference only — ideas worth considering, not enforced rules. The project is Groovy on the Hubitat sandbox; FastMCP is Python. Not every pattern transfers.**
- MCP 2026-07-28 specification — modelcontextprotocol.io/specification/2026-07-28/; the authoritative shapes are in the published schema at github.com/modelcontextprotocol/modelcontextprotocol `schema/2026-07-28/schema.json`. Adopted — see *Schema design → Next-revision protocol* for the era model and the exact status/error mappings. The transport rules (Request Metadata, Server Validation, Backward Compatibility) live at modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http.

PR #202 (merged 2026-05-19) established the readOnlyHint/destructiveHint baseline on every shipped tool; issue #238 completed the four-hint surface (idempotentHint + openWorldHint).
