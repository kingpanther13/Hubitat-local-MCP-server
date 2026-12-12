# Library modules

Read this before adding a library under `libraries/` or moving code into one.

The server is split into Groovy `#include` libraries. `#include` is a textual paste: the hub inlines the library body into the app's class at parse time. A library method can therefore call a main-app method and the other way round, and `state`, `atomicState` and string-named handlers resolve as if the code were written in the app.

## What goes where

- The library holds everything about a tool: its definition (in a `_getAllToolDefinitions_part<Name>()` chunk), its implementation, helpers only it uses, and its metadata chunks (`_readOnlyToolNames_part<Name>`, `_idempotentWriteToolNames_part<Name>`, `_openWorldToolNames_part<Name>`, `_developerModeOnlyToolNames_part<Name>` where non-empty, and `_toolDisplayMeta_part<Name>` always).
- The main app holds what crosses domains: gateway membership in `getGatewayConfig()`, the one-line dispatch case in `executeTool()`, the gateway entries of the display-meta map, and the getters that aggregate the chunks.
- New tools are written library-first. Only the gateway entry and the dispatch case go in the main file.
- A library is a cohesive domain, not one file per small tool group. Tools that share a domain helper belong in the same library.
- A helper used by one library lives in that library. A helper used across domains stays in the main app, even though a library-to-library call would compile: a helper many domains call should not be buried in one of them. The classic-app wizard helpers (`_rmFetchConfigJson`, `_rmClickAppButton` and the rest) stay in main for this reason.
- A library never `#include`s another library.

## File rules

- `library(...)` is the first line of the file, with nothing above it. The hub reads the first `library` it finds as the declaration, so a block comment containing that word above it fails the save with `Cannot parse library definition`.
- After that line, `//` comments may go anywhere. A `/* */` block goes inside a method body: sandbox lint refuses one that starts at column 0.
- Handler names passed to `subscribe` and `schedule` are string literals, never bare identifiers.
- `preferences {}`, `mappings {}` and any other file-scope closure stay in the app. Closures inside a method travel with the method.

## Adding a library

1. Create `libraries/<name>.groovy` starting with `library(name: "<Name>", namespace: "mcp", author: "...", description: "...")`.
2. Add `#include mcp.<Name>` near the top of `hubitat-mcp-server.groovy`, register the definition chunk in `getAllToolDefinitions()`, and add each metadata chunk to its aggregator getter.
3. Add the library to `IncludeResolverSpec`'s real-libraries case. The Spock harness resolves `#include` by itself.
4. Nothing to register in the builder: it finds the library by its first line. A library with no `#include`, or one included twice, fails the build.

## Delivery

- Users install two files: the parent app with every library inlined, and the rule app. `tools/build-release-app.py` builds them, and the build is byte-deterministic.
- Nothing under `dist/` is committed. The published files live on the bot-only `bundle-artifacts` branch, written by `publish-bundle-artifact.yml` on every push. Do not rebase or hand-edit that branch.
- Installs by commit always use the immutable `shas/<sha>/` entry. Only the package manifest points at `branches/main/`.
- A fork PR's build is published under `shas/<sha>/` only, never under `branches/`, because a fork branch named `main` would overwrite what users install.
- A library bundle is not used for delivery: installing one recompiles every app that includes a changed library, which timed out package updates on real hubs. Keep the single inlined file.
- To try a library change on a hub by hand, install the built `dist/hubitat-mcp-server.groovy` over the app. It carries every library.
