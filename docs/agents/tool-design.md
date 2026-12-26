# Tool design

Read this before adding, renaming, merging or re-describing an MCP tool. It holds the decisions behind the tool surface. What each tool does is in its definition and in the served tool guide, not here.

## Naming

- Every tool name starts with `hub_`. Prefixing tools by service measurably helps models pick the right one.
- After the prefix the name reads verb-noun, with the verb from the table below and the most natural noun for the entity (`rule`, not `rm_rule`, where the context is clear).
- `manage_` names a gateway that holds at least one write. `read_` names a gateway whose every tool is read-only. A client can then enable every `hub_read_*` gateway and gate every `hub_manage_*` one.
- Gateway read/write split: a read-only tool is reachable from a `hub_read_*` gateway or as a flat tool. It may also appear in a `hub_manage_*` gateway for workflow reasons, by listing the same tool in both. Sandbox lint fails a read that only a `manage_` gateway reaches.
- A tool may belong to more than one gateway.
- A flat tool may use `manage_` only when it dispatches a small set of actions (four or fewer) on one noun and a gateway would be overkill. `hub_manage_virtual_device` and `hub_manage_mode` are the existing ones. Ask the maintainer before adding another.
- Renames are hard renames. Clients refresh their tool list on update, so no alias or deprecation shim ships.

## Verbs

A tool uses exactly one verb from this table. Do not add a verb when one of these fits.

| Verb | Meaning | Folds in |
|---|---|---|
| `list` | Plural read, returns an array of summaries | — |
| `get` | Singular read or a diagnostic verdict | `find`, `check`, `validate` |
| `search` | Read with a query, returns a ranked array | — |
| `test` | Dry run with no side effects | — |
| `create` | Write that produces a new entity | `install` |
| `update` | Write that changes some fields of an entity in place (PATCH-like) | `rename` |
| `delete` | Write that destroys an entity (no ID = delete all) | `clear`, `remove` |
| `set` | Write that assigns one value or state (`set_X_<attr>`) or replaces an entity wholesale (`set_X`, PUT-like) | `pause`, `resume`, `enable`, `disable`, `lock`, `unlock`, `mute`, `unmute`, `start`, `stop`, `open`, `close`, `assign`, `unassign` |
| `call` | Invoke a method, service or device command | `send`, `dispatch`, `invoke`, `request`, `evaluate`, `run`, `force`; also `pause`/`resume`/`start`/`stop` as actions of a `call` tool that dispatches runtime commands |
| `manage` | Gateway that holds writes, or a flat multi-action tool (see Naming) | — |
| `restore` | Re-apply a prior backup | — |
| `import` / `export` | Round-trip serialization | — |
| `clone` | Duplicate an entity | — |
| `read` / `write` | The file tools (`hub_read_file`, `hub_write_file`); `read` is also the verb for read-only gateways | — |
| `report` | Only `hub_report_issue` | — |
| `reboot` / `shutdown` | Only in the destructive-operations gateway | — |

`set` and `update` differ on purpose: `set_X_<attr>` assigns one value, `set_X` replaces the whole entity, `update_X` changes a subset of fields. One existing tool keeps `install` (`hub_install_bundle`); do not add another. Action names inside rule documents are not tool names and are not bound by this table.

## Parameters and result keys

- Parameters are camelCase, matching the hub's own MCP tools (`ruleId`, `deviceId`). Acronyms count as words (`importUrl`). This covers keys inside an object argument the server defines, not hub wire names passed through unchanged.
- Result keys are camelCase too, with no aliases.
- `ToolParameterNamingSpec` and `ToolResultKeyNamingSpec` enforce both. The parameter spec cannot see the keys of an object argument that is declared without `properties` and checked by a key list in code, so name those by hand and refuse unknown keys there.
- Name a parameter for what it is: `deviceId`, not `id`.

## When to merge tools

1. Two tools that make opposite changes to the same thing (enable and disable, pause and resume) become one `set_<noun>_<attribute>` tool, named for the attribute, not for one of the verbs. Use a boolean for two states and an enum for three or more.
2. A flat tool with an action enum is allowed only when the actions share a noun, there are four or fewer, and a gateway would be overkill. `hub_call_rule` carries five by maintainer decision.
3. Tools that are always called one after the other, with nothing useful in between, become one tool.
4. Tools that differ only in a filter or projection become one tool with an optional parameter.
5. Do not merge tools whose error modes, safety gates or payload shapes differ, such as a write that needs `confirm` and a backup with a read that needs neither. Do not merge a time-critical tool with one whose schema would add context to every call. When unsure, keep them separate.

## Annotations and display metadata

- Every tool declares all four hints. `readOnlyHint`: no change to the environment. `destructiveHint`: the change cannot be undone. `idempotentHint`: safe to repeat with the same arguments. `openWorldHint`: the tool reaches past the hub to the internet; the hub, its devices and its radios are the closed world.
- A tool is classified by adding it to the matching chunk in its domain library, not in the main file. A tool left out of every chunk is treated as a non-idempotent destructive write.
- `destructiveHint` is left off reads on purpose, as the MCP spec only gives it meaning for writes. `openWorldHint` is always sent, because the spec's default for a missing value is true.
- `McpToolAnnotationsSpec` snapshots the classifications, so every change to one goes through review.
- Every tool and every gateway has a display-meta entry: a Title Case `title` and a one-sentence `summary` of at most 140 characters that ends with a period. A PR that adds, renames or removes a tool updates it in the same PR. `ToolDisplayMetaSpec` fails otherwise.

## Descriptions

Tool descriptions are sent to the model on every turn and are what it reads when choosing a tool.

- The first line says what the tool does.
- The body says when and how to use it: performance notes, paging, behaviour the caller would not guess.
- A write tool's description carries its safety warning and what to check before calling.
- Write down implicit context: terminology quirks, query constraints, how resources relate.
- Where a tool returns an identifier, return a meaningful name with it. Models retrieve by name far more accurately than by opaque id.
- Match length to complexity: one or two sentences for a simple tool, three or four or more for a complex one. Cut padding, a fact repeated between the description and a parameter, and prose that lists what the schema `enum` already lists. Never cut purpose, scope, critical formats, safety or behaviour quirks to save bytes.
- The flat tool list has a hard size cap (124,000 bytes, and over the cloud also 127,500 bytes once JSON-escaped again), and over it a flat-mode client sees no tools at all. Wrap advanced or optional detail in `[[FLAT_TRIM]]...[[/FLAT_TRIM]]`: it is stripped from the flat list and kept in gateway mode. The same content must also be in the served guide, because a flat-mode client cannot see trimmed text and cannot switch modes.
- Wrap text about the legacy rule engine in `[[LEGACY]]...[[/LEGACY]]`, in a description or in the guide. It is served only while that engine is shown.
- Put a format example in the parameter's own description. Put worked examples in the served guide.
- No issue or PR numbers in anything the server sends.
- Names, descriptions and parameter descriptions feed the tool-search index, so use the words a user would use for the task.
- When a tool has a guide section, point its error and `note` text at it. Agents skip the guide unless a result sends them there.

## Schemas

- The `inputSchema` root is `type: "object"` with `properties`.
- Use `enum` where the allowed values are a fixed set.
- `required` is present only when there are required parameters.
- `outputSchema` and `structuredContent` are not used. Results are JSON text in `content`.

## Errors

- A bad argument throws `IllegalArgumentException`. The dispatcher returns it as a tool result with `isError: true`. The throw must come before any side effect, because the caller is expected to correct the argument and call again.
- A failure at run time returns `[success: false, error: <what happened>, note: <what to do next>]`. Do not throw. The dispatcher marks every result whose top-level `success` is `false` with `isError: true`; a tool does not set it.
- Error text says how to recover.

## Response size

- A tool that can return a long list supports `cursor` and `nextCursor`, unless its response always fits the result cap.
- Where a short and a detailed form are both useful, offer a `responseFormat` enum.
- The result-size guard is a backstop. Filter, page or project inside the tool instead of relying on it.

## Sources

- Anthropic, *Writing effective tools for agents*: anthropic.com/engineering/writing-tools-for-agents
- Anthropic, *Advanced tool use*: anthropic.com/engineering/advanced-tool-use
- Anthropic, *Code execution with MCP*: anthropic.com/engineering/code-execution-with-mcp
- MCP specification: modelcontextprotocol.io/specification/2026-07-28/
- MCP blog, *Tool Annotations as Risk Vocabulary*: blog.modelcontextprotocol.io/posts/2026-03-16-tool-annotations/
