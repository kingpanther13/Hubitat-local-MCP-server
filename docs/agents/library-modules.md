# Library modules (`#include`)

Read this before adding a library or moving code into one.


The server is being split out of the single `hubitat-mcp-server.groovy` monolith into Groovy `#include` libraries under `libraries/`. `#include` is a **textual paste**: the library body is inlined into the app's compiled class at parse time (no method boundary, no separate runtime), so library methods, `state`/`atomicState`, and string-literal `subscribe`/`schedule` handlers all resolve as if written in the app. Read this before adding or moving code into a library.

## What moves to the library vs stays in the app

**EVERYTHING per-tool lives in the tool's domain library — one file per tool edit.** When you extract a tool group (or author a new tool), the library carries:

- the tool **definitions**, in a `_getAllToolDefinitions_part<Name>()` chunk method that `getAllToolDefinitions()` in the main app concatenates;
- the **implementation methods** plus any domain-private helpers;
- the **per-tool metadata**, in part methods the main getters aggregate: `_readOnlyToolNames_part<Name>()` (read/write classification), `_idempotentWriteToolNames_part<Name>()`, `_openWorldToolNames_part<Name>()`, `_developerModeOnlyToolNames_part<Name>()` (only where non-empty), and `_toolDisplayMeta_part<Name>()` (friendly title + overrides-menu summary — every library has this one).

What **stays in `hubitat-mcp-server.groovy`**: the **gateway config** entries in `getGatewayConfig()` (gateway membership is cross-domain), the `executeTool()` **dispatch cases** (one line per tool), the gateway entries of the display-meta map, and the annotation/permission *machinery* (`annotationsForLeaf`/`annotationsForGateway` and the aggregator getters themselves). So the per-tool split is: **library** = definition + implementation + domain-private helpers + classification membership + display meta; **main** = gateway membership + the one-line dispatch case. The native-RM cluster (retained backup helpers / runtime controls / deletion) is extracted into `McpNativeRulesLib` (issue #209) — its tool defs, RM-exclusive implementations, and metadata parts live there. The **shared classic-dynamicPage wizard primitives** (`_rmFetchConfigJson`, `_rmClickAppButton`, `_rmWriteSettingOnPage`, `_rmPostSettings`, `_rmCollectInputSchema`, `_rmBuildSettingsBody`, `_appTypeRegistry`, `_ruleCompiledState`, `normalizeRuleId`, …) stay in main by design: the devices, app-cloner, code-management, and visual-rules libraries all call them, and burying a helper with that many callers inside one domain's library makes every other caller reach across modules to find it (the textual paste means a library-to-library call resolves fine -- this is a maintainability rule, not a technical limit). They are generic-across-domains helpers, the same category as `hubInternalGet`.

`tests/sandbox_lint.py` resolves the `#include`'d library modules before its TOOL_COUNT / read-write-split checks (library-contributed defs AND `_readOnlyToolNames_part*` / `_developerModeOnlyToolNames_part*` chunks are counted), and the Spock harness re-inlines the library so its specs compile unchanged. Shared **generic** helpers (`hubInternalGet`/`hubInternalGetRaw`/the `hubInternal*` family, `mcpLog`, `requireDestructiveConfirm`, `_paginateList`, `formatTimestamp`, `getHubSecurityCookie`, `findDevice`, `_resolveDirectAppId`, `backupItemSource`, `_fetchSourceFromUrl`, the validation functions, the debug-logging engine, etc.) stay in main; libraries call them (resolved after the textual inline). Do NOT cross-`#include` one library from another.

New tools are authored **library-first**: definition + impl + metadata parts in the domain library from day one, with only the gateway entry + dispatch case added to the main file.

## Library granularity + helper placement

- **Group by cohesion + shared domain helpers, not one library per tiny group.** A library is a cohesive *domain* (e.g. all room tools, all bundle tools). Tools that share a domain-specific helper belong in the SAME library so the helper isn't duplicated or cross-`#include`d. Multiple small tool groups MAY share one library when they're cohesive.
- **Helper placement:** a **generic** helper used across many domains (`hubInternalGet`, `mcpLog`, `requireDestructiveConfirm`, `_paginateList`, `formatTimestamp`, …) stays in **main** so any library can call it (textual paste means library code calls main methods, and vice versa, within the one compiled class). A helper used by only **one** library's tools lives **in that library** (e.g. `_parseBundleContent` in `McpBundlesLib`). Place each helper where it minimizes confusion; don't relocate a shared helper into a library that makes other callers reach across modules.

## HPM delivery — one inlined parent, no bundle

HPM installs two files: the parent app with every `#include` library inlined, and the child app. `tools/build-release-app.py` builds them into `dist/` (gitignored): each `#include ns.Name` line is replaced by the body of the `libraries/*.groovy` whose line 1 declares it (the hub's own paste, as `IncludeResolver` does it), every library must be included exactly once, and `tools/strip_source.py` then removes comments and blank lines outside string literals — indentation, line breaks and the leading file header (its ` * Version:` line feeds the release tooling) are kept. The build is byte-deterministic. Why not a library bundle: a bundle install recompiles every app that includes a changed library, and HPM's own app save then queues behind that compile — on a C-8 that was a 302 s timeout plus retry (573 s total), against one 256–281 s update for the inlined, stripped parent (compile time scales with bytes). The repo stays modular; only the shipped file is inlined.

**Delivery is UNIFIED on the bot-only `bundle-artifacts` branch — the path e2e proves IS the path users ride.** `publish-bundle-artifact.yml` builds both files on EVERY push (no paths filter, so release-bot commits get entries too) and stores them, each with a `.size` marker, under `branches/<branch>/` and `shas/<full-sha>/`. Nobody rebases that branch, so it has zero conflict surface. Nothing under `dist/` is committed; there is no pre-commit hook, no drift gate, and no post-merge rebuild workflow. The workflow and branch keep their bundle-era names, and the `mcp-libraries.zip` entries published before the switch stay, so old refs still resolve.

- **HPM users** — `packageManifest.json`'s `apps[].location` points at `branches/main/`, updated by the same workflow on every push to main; `bundles` is empty.
- **PR e2e** (`mcp_watchdog_deploy.sh`) builds the files in CI with the same builder, requires the PR's `shas/<sha>/` entry to be byte-identical, and installs the parent from it — deterministic builds make those bytes identical to what `branches/main/` will serve once the PR merges. Fork PRs never trigger that push workflow, so once the `approve` gate clears, `hub-e2e.yml`'s `fork-bundle` job builds the PR with main's builder and publishes the same `shas/<sha>/` entry to this repo (never a `branches/` key — a fork branch named `main` would overwrite what HPM serves), and the e2e job points `PR_RAW_BASE` at this repo for every PR (raw.githubusercontent.com serves fork-network commits from the base repo).
- **`install_main`** (`watchdog_v3.py install-main`) installs main at its current SHA from that SHA's `shas/` entry, and refuses when main has no published entry yet. V3 installs only from `shas/<ref>/` (immutable), never from `branches/main/`.
- **`hub_update_package`** — for a manifest without `bundles`, fetches the parent and child from `shas/<ref-sha>/` (artifact-first, probing the `.size` marker), falling back to `branches/main/` only when the ref is main; legacy refs whose manifest still lists `bundles[]` keep the bundle path unchanged.

**Hubs upgraded from the bundle era** keep the `mcp_libraries` bundle and its `mcp` libraries as unused code (HPM never uninstalls a bundle dropped from a manifest). Nothing deletes them automatically — every library save or delete stalls the server app for ~140 s — so users remove them by hand if they want.

The `sandbox-lint` workflow runs the builder in-PR as a build smoke, and `groovy24-parse` parses and size-checks the built `dist/` files — exactly what ships.

## BP20 — library file hygiene

- The `library(...)` declaration MUST be the **first line** of the file. **Zero file-scope commentary before it.**
- After the `library(...)` line, `//` comments may go anywhere, file scope included. Block comments (`/* */`) go inside method bodies: sandbox lint refuses one that starts at column 0. When a library is saved the hub drops `//` comments and reads the first `library` it finds as the declaration, so a `/* */` block containing that word above the declaration fails the save with `Cannot parse library definition`; keeping the declaration on line 1 (the bullet above) rules that out.
- Use **string-literal** handler names for `subscribe`/`schedule` (never bare identifiers).
- Do NOT move `preferences {}`, `mappings {}`, or any **file-scope** closure into a library (root-level DSL / unverified closure binding under `#include`). Method-scoped closures travel with their enclosing method through the include system.

## Adding (or extracting into) a library — checklist

1. Create `libraries/<name>.groovy` starting with `library(name: "<Name>", namespace: "mcp", author: "...", description: "...")`, then the impl methods, the `_getAllToolDefinitions_part<Name>()` def chunk, and the metadata part methods (`_readOnlyToolNames_part<Name>` / `_idempotentWriteToolNames_part<Name>` / `_openWorldToolNames_part<Name>` where non-empty, `_toolDisplayMeta_part<Name>` always).
2. Add `#include mcp.<Name>` near the top of `hubitat-mcp-server.groovy`, register the def chunk in `getAllToolDefinitions()`, and add each metadata part to its aggregator getter.
3. Nothing to register in the builder: `tools/build-release-app.py` finds the library by its line-1 declaration and inlines it at its `#include`. A library file with no `#include` (or a second `#include` of one) fails the build.
4. Do NOT commit anything under `dist/` (gitignored) — delivery is the `bundle-artifacts` branch, fed automatically on push (see "HPM delivery" above). Run `python tools/build-release-app.py` locally only to check the build.
5. The Spock harness auto-resolves `#include` via `src/test/groovy/support/IncludeResolver.groovy` — no harness edit needed. Add the library to `IncludeResolverSpec`'s data-driven real-libraries case.
6. Keep the gateway membership and the `executeTool` dispatch case in main; everything else per-tool — definitions, impls, domain helpers, classification membership, display meta — lives in the library (see "What moves to the library vs stays in the app" above). `check_include_library_lockstep` (sandbox_lint) verifies `#include` lines and library files match one-to-one.

To try a library change on a hub by hand during dev, install the built `dist/hubitat-mcp-server.groovy` over the app — it carries every library, so no library install is needed.
