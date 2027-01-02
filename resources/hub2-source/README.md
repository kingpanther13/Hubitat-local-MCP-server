# Hubitat admin-UI source bundles (`/ui2/js/`)

> [!WARNING]
> **Nothing in this README is to be trusted at face value.** Its endpoint notes, fields, values and shapes
> were written by hand from the bundles and from captures, and parts of it are wrong or out of date. Before
> code or tool text relies on an endpoint, a field or a value named here, check it against a live hub
> running current stable firmware, and fix this file where it is wrong.

This folder vendors Hubitat's first-party browser JavaScript — the code that
powers the hub's `/ui2/` admin UI — as a reference for interoperability work
with the hub's HTTP surface. Every file is downloaded verbatim from a hub at
`http://<hub-ip>/ui2/js/<file>`, and every script is from the current stable
platform: a refresh replaces the whole set, so no copy of an older build stays
here to be read as current. One change is made to the bytes: the Google Maps
browser key in the location pages (`vue-hub2-hub-details-drawer`,
`vue-hub2-onboarding`) is replaced with `GOOGLE_API_KEY_REDACTED`.

**Two distinct UIs ship in `/ui2/`, and both matter here:**

| File(s) | What it is |
|---|---|
| `vue-hub2.min.js` (~717 KB) | The modern **Vue 3 SPA**'s shell — routes, the chunk-filename map (`.u=function(e)`) for every lazily-loaded chunk, the alert store (`/hub/alertsJson`, `/hub/dismissAlert`), and the components that were not split out. Grep it for routing |
| `vue-hub2-<name>.min.js` (79 files, plus `vue-hub2-8734.min.js`) | One chunk per page or shared component: every name in the shell's map. A page's endpoints are in its own chunk, for example `vue-hub2-apps` (`/hub2/appsList`), `vue-hub2-app-code-editor` (`/app/saveOrUpdateJson`), `vue-hub2-network-settings`, `vue-hub2-hub-mesh`, `vue-hub2-backup-restore`, `vue-hub2-logs`, `vue-hub2-dashboards`, `vue-hub2-swap-device`, `vue-hub2-hub-variables` |
| `vue-hub2-device-details.min.js`, `vue-hub2-device-details-shared.min.js` | Device details and shared configuration components; use these for device read/write contracts, including preferences and Assistants |
| `vue-hub2-visual-rule-builder-20.min.js` (~699 KB) | The **Visual Rule Builder 2.0** chunk — the entire 2.0 editor: graph compose/decompose, dialogs, and its own endpoints. `vue-hub2-visual-rule-builder.min.js` is the 1.0 builder |
| `appUI.js`, `main.js`, `helpers.js`, `hub2utils.js`, `hubitat.min.js`, `success-compiled.js` | The **classic server-rendered `dynamicPage` engine** — the client side of the legacy app-config flow that Rule Machine and every other classic app still use |

The shell also loads three chunks by number, which its filename map does not
name. `vue-hub2-8734.min.js` is vendored: beside UI-library components it holds
the Activity page's feed (`/activity/apps`, `/activity/devices`,
`/activity/events`). `vue-hub2-923` (a charting library) and `vue-hub2-7137` (an
image) hold no hub path and are left out, as are the third-party libraries the
hub serves beside these (jQuery, CodeMirror, Moment and the like).

## Capture state

**2026-12-25, platform 2.5.3.161 (C-7):** every script in this folder. The capture
replaced the earlier mixed set (a 2.5.0.143 single-file SPA and readable classic
engine beside a 2.5.2.129 shell and sixteen chunks) and added the 64 chunks that
were not vendored before. `vrb2-authoring-guide.md` has its own capture date in
its header. SHA-256 of the main scripts:

- Shell (`vue-hub2.min.js`): `75a6b61c835a4dbb9ec556410f8166a06d3b5dbe3336fee3d40a292ed58fddcd`
- Device details: `f7228b9e0fd118a1e2c47cb1e036ee867d80d02cd15ee052741434f6475400d8`
- Shared device details: `fdc0e0ba22da093f707bd362d89fd913820b1a8d8b4f2bab7ba02613b049dcee`
- VRB 2.0: `20f89e9cf12ebb920b398545977c9ac5d80b755aa7cd79ee0b3d930615e4aa36`
- `appUI.js`: `84a8f0fb137cb65b787d322c6878c59b9b542da938d5b35571936957ef1a0d28`
- `main.js`: `7de49a60ee7b219ab026feb762aac7cc9d2dd61fabf89c0157fa12d679b7a9b0`

Every endpoint path the MCP server's code names that the earlier set held is in
this one too. Paths in the inventory below that no vendored script references
any more say so in their row.

The device chunks are the primary device interoperability reference. The current UI reads
`/device/fullJson/<id>` and consumes `settings`, `inputValues`, and `device`
separately. Driver declarations/defaults and saved device values are distinct.
A multiple-enum saved value reads back as a JSON-array string (`["red"]`) when
it was saved that way, and comma-joined when it was saved as a list (see
`/device/preference/save` below). Device reads accept both.
The shared component supplies the current `/device/update` form and
`/device/updateAssistants` JSON contracts.

The hub serves every file minified and ships no source maps, so these bundles are
the only form available — but **string literals survive minification**
(capability names, field keys, endpoint paths), and so do the classic engine's
function names (`jsonSubmit`, `buttonClick`, `changeSubmit`), so plain `grep` is
the fastest way to find a feature's data shape. A file is one or a few very long
lines: cite a string to grep for, never a line number.

## Why these live in the repo

Several issues need the MCP server wired to hub features whose contract is the
JSON/form payload the browser sends, not something the server documents. The
two UIs split the work:

- **Vue SPA (`vue-hub2.min.js` and its chunks)** — the contract for pages and apps
  written in Vue (Visual Rules Builder, device swap, hub variables, …) is the JSON
  the Vue components send. The bundle is code-split, so a feature's body lives in
  a chunk, not the shell — Visual Rule Builder 2.0 is in
  `vue-hub2-visual-rule-builder-20.min.js`, device swap in
  `vue-hub2-swap-device.min.js` (the `/hub2/swapDevice` rows below) and hub
  variables in `vue-hub2-hub-variables.min.js` (the `/hub2/variables` row).
- **Classic engine (`appUI.js` + `main.js`)** — the contract for Rule Machine
  and the other classic `dynamicPage` apps is the form/settings POST this
  jQuery engine performs on `submitOnChange`, button clicks, and page
  transitions. **This is the genuine wire-format reference for the MCP
  server's native-RM tools.**

## Classic-page engine — the RM wizard contract

The classic config page (`/installedapp/configure/<id>`) loads this set. The
two load-bearing files:

- **`appUI.js`** (35 KB) — the `dynamicPage` driver. Implements `submitOnChange`
  (the per-field re-POST that re-renders the wizard) and `stateAttribute`
  button encoding. Endpoints it calls: `/installedapp/update/json` (settings
  POST), `/installedapp/btn` (button click), `/installedapp/ssr/` (server-side
  page render), `/installedapp/collapseCallback/`, `/installedapp/grouping/`,
  `/device/listJson`.
- **`main.js`** (152 KB) — the broader classic app-list / app-config UI logic:
  `submitOnChange`, `formAction`, `nextPage` / `btnNext` page navigation,
  `AppButtons`, plus `/installedapp/status/`, `/installedapp/createchild/`,
  `/installedapp/disable`, `/installedapp/configure/`.

Supporting files:

- **`helpers.js`** (6.8 KB) — shared UI helpers (`/installedapp/list`).
- **`hub2utils.js`** (1.8 KB) — small shared utility shims.
- **`hubitat.min.js`** (33 KB) — **not** the dynamicPage engine: the Handlebars
  template runtime (`registerPartial`/`registerHelper`/`unregisterDecorator`),
  modal / z-index helpers (`showModal`, `updateZIndex`), and the hub-control
  toolbar (`reboot`/`shutdown`/`zwaveRepair` via jQuery `.ajax`). Vendored for
  completeness of the classic `/ui2/js` set.
- **`success-compiled.js`** (650 B) — tiny precompiled Handlebars template bundle.

### Classic form behaviours the native form engine mirrors (observed on a hub)

- **A form submit posts every rendered input.** The browser sends a value for each
  input on the page, so an input with no stored value is saved with its page
  `defaultValue` when the page is submitted or left (a Room Lights `offMeansPage`
  Done stores `luxOff=100` without the user touching it). The form engine posts
  those defaults too; password inputs are never defaulted.
- **A sub-page fetched directly has no breadcrumb trail.**
  `GET /installedapp/configure/json/<id>/<page>` answers `pageBreadcrumbs:"[]"`
  (URL-encoded `%5B%5D`), so the page offers no previous-page Done. Reached through
  its parent's link the trail is `["<parent>"]`; supplying that trail on the
  submit (`pageBreadcrumbs=%5B%22<parent>%22%5D` with `_action_previous=Done`) makes
  the Done return to the parent as the browser's would.
- **`_action_done` (platform 2.5.2.135).** A page with both `nextPage` and
  `donePage` (a `dynamicPage(..., nextPage:, donePage:)` without `install`) renders
  `<button name="_action_done" value="Done">` with no `type="button"`, so appUI.js's
  click handler never sees it and the browser natively GETs
  `/installedapp/configure/<id>/<crumbs>/<page>?<every input>&_action_done=Done`.
  That GET saves no input: the hub stores the whole query as the setting
  `hubitatQueryString` (a JSON list of `{name,value}`) and renders the same page.
  Posted to `/installedapp/update/json` instead, the fields save and the same page
  renders again; neither path returns a `location` or the done page, installed or not.
- **Default fields.** Only an app whose `preferences` holds sections and no pages
  makes the hub send `defaultFields: true` (and `modeMap`); dynamic pages, static
  `page()` blocks and pages with their own `label`/`mode` elements do not, and no
  built-in app's first page does. The partial renders `<input name="label">`
  (value `app.label`) and `<select name="mode[mode]" multiple>` with the hidden
  `mode[mode].multiple=true`; the browser posts `label=<text>` and
  `mode[mode]=<JSON array of mode ids>` (`[]` when none), never as `settings[...]`.
  A page's own `label` element posts the same `label` plus `label.type`, its `mode`
  element the same `mode[mode]`. A `label` posted in the same request as
  `mode[mode]` is not stored; the next request that posts `mode[mode]` applies it.
  Posted alone it is stored at once, with or without a Done. The partial posts
  `label` with every `mode[mode]`; a `mode[mode]` posted without it can leave the
  app showing the label it had before the last rename, so the form engine posts
  the current label with a mode write. Even then the save of a `mode[mode]` can
  store an older label: on one hub, a rename followed by a mode write left the
  previous label in 4 of 8 tries, while the label posted alone landed 8 of 8. So
  after a mode write, on these fields or a page's own `label` and `mode` elements
  (which lose the name the same way), the form engine reads the stored label and,
  when it is not the one posted, posts `label` alone (at most twice) and reports
  `labelRestored`. It reads `/installedapp/statusJson/<id>` (`installedApp.label`,
  `trueLabel`, `version`): the page that answers the post shows the label posted,
  not the one stored, and `/installedapp/configure/json/<id>` runs the first
  page's code again. A Done, Next or link follows as its own post;
  a Cancel is one post, with no check.
- **The page's checks are in `main.js`, and the server reads them there.** Its Handlebars
  templates hold them as text: the `main` template routes each input type to the template
  that draws it, `input` gives `number` a `step="1" min="0"` and `decimal` a `step="0.01"`,
  and each template draws `required`, `pattern` and the field's `range` or not. The server
  reads that file once per hub version (`_uiPageRules`), so its own copy of these rules is
  gone. The browser runs the checks only when it leaves the page (Done, Next, Back, a link
  to a sub-page): a `submitOnChange` save and a button press send the value as typed, and
  the hub stores it (150 in a `0..100` number, letters in a number, Feb 31). An email
  address's syntax is checked by the browser alone; no hub file holds that rule. A
  `file-text` input's required mark sits on a hidden box, which a browser never checks
  (observed 2026-12-28, platform 2.5.3.161).
- **Buttons drawn in text.** `buttonLink`, `buttonLinkWithConfirm` and `buttonLinkDisabled`
  return the HTML of a button for a paragraph: a hidden `<name>.type` input, the element
  with `onclick='buttonClick(this)'` or `confirmAppAction(this)` (its question in
  `data-confirmation-message`), then a hidden `settings[<name>]`. An app can write that
  HTML itself with its own `onclick`, even with an empty name (Sonos Advanced Controller's
  Create preset); the hub cannot press such a button.
- **Rule Machine's own word on blocks.** While an action list ends inside an open block, the
  rule's state holds `inIf` or `inRepeat` (set when the actions are next drawn, not by the
  editor's Done), and the Actions page draws the buttons `butElse`, `butEndIf` or
  `butEndRep` for what the innermost block can take. The rule is saved either way and
  `broken()` stays false. The Actions page prints `*** malformed IF-THEN-ENDIF ***` once, on
  the render that answers a delete leaving an END-IF without its IF; it prints nothing for a
  leftover ELSE or END-REP, or after a move. With a leftover END-IF earlier in the list its
  Add END-IF button adds nothing (observed 2026-12-28).
- **No `image` element.** Apps have no `image()` method (a page calling it errors
  with "No signature of method ... image()"); main.js draws images only as an
  `href`'s `image:` option.
- **A `time` input sends `HH:mm`** (24-hour, hub time) as `settings[<name>]`; its
  `hours[..]`, `minutes[..]` and `amPm[..]` fields post empty. The page save
  stores whatever it is sent, unchecked, and the page shows any stored form but
  `HH:mm` as an empty input, which the next Done saves as empty. An app's
  `updateSetting(name, [type: 'time', value: ..])` checks the value itself: it
  keeps a clock, stores a full date and time as its `HH:mm` in hub time, and
  throws on anything else (observed 2026-12-22, platform 2.5.3.152).
- **A Rule Machine rule created on platform 2.5.3.158 stored no `broken` flag.** Its
  `installed()` logged "Cannot invoke method acquire() on null object" and stopped,
  from the hub's own Create New Rule button too, so `/app/ruleBuilderJson/<id>`
  has no `broken` key until the rule's own `broken()` check runs. The rule is
  usable afterwards. On 2.5.3.152 the install stored the flag (observed
  2026-12-22 on a C-7), and on 2.5.3.161 a new rule logs only `Initialized`
  (observed 2026-12-25 on a C-7).
- **The Visual Rule Builder 1.0 save answers 405 on platform 2.5.3.158.** That is
  a POST to `/app/ruleBuilderJson/<id>` (observed 2026-12-22); the release notes
  call 1.0 rules read-only and point to a migration tool that moves a rule to
  2.0. Pause has its own endpoint (`/app/ruleBuilderPause/<id>/<bool>`), which
  still pauses and resumes a 1.0 rule there (observed the same day).
- **A disabled Visual Rule 2.0 still has its document.** `/app/ruleBuilder20Json/<id>`
  answers `success:false` for it, but `/app/ruleBuilderJson/<id>` returns the
  rule's stored state: `ruleJson`, `graphDocument`, `validationErrors` and
  `rulePaused` (`{}` when it was never saved), without the name, which
  `/installedapp/json/<id>` has. The hub refuses a save ("Enable this app before
  editing it.") and answers `success:true` to a pause that changes nothing
  (observed 2026-12-23, platform 2.5.3.158).

### On the "Rule Machine is a black box" note

The Vue bundle treats RM (and every classic app) as a black box — it iframes
`/installedapp/configure/<id>?embed` and lets the server-side `dynamicPage`
HTML do the work. That is true **of the Vue layer only**. The classic engine
above (`appUI.js` / `main.js`) is the client that drives that `dynamicPage`
flow, so the RM wizard's submit / button / page-transition protocol **is**
documented here — on the classic side, not the Vue side.

### RM 5.1 action / condition field wire formats (live-probed)

Field names live-discovered by driving the `doActPage` wizard on a test hub
(the picker option values survive minification but the field-reveal ORDER does
not — each is `submitOnChange`-gated on the field before it). All indices are
per-action; `<N>` is the action index unless noted.

- **HSM as an action** — actType `lockActs` ("Control HSM, Garage Doors,
  Locks, Valves or Thermostats"), actSubType `getSetHSM` ("Control Hubitat
  Safety Monitor"). Command field `alarm.<N>` (enum, dotted index). Option
  values are BARE tokens (not the Vue `hsmArm*` tokens): `armAway`, `armHome`,
  `armNight`, `disarm`, `rearm`, `disarmAll`, `armRules`, `cancelAlerts`. There
  is no `armAll` value. `getSetHSM` appears in the subtype list only when HSM is
  installed on the hub. The only other revealed field is the generic
  `delayAct.<N>` ("Delay?").
- **Switch "only switches that are on/off"** — the on/off subtype
  (`switchActs`/`getOnOffSwitch`) reveals `optSwitch.<N>` (bool, "Command only
  switches that are on?") ONLY AFTER a device is selected in `onOffSwitch.<N>`
  — so it must be written after the device picker. Sibling bool that also
  reveals: `trackSwitch.<N>` ("Track event switch?").
- **Wait for Events per-event "and stays for" duration** — the per-event
  `stays-<N>` toggle (bool) reveals THREE DASH-indexed duration fields
  `SHours-<N>`, `SMins-<N>`, `SSecs-<N>` (number). Note the DASH index differs
  from the trigger's no-dash `SHours<N>`. `<N>` is the 1-based per-event index
  (same dash-index as `tCapab-<N>`/`tDev-<N>`/`tstate-<N>`). waitEvents does not
  NPE on a partial duration the way the trigger does, but all three are written
  (default 0) for a clean total-wait computation.
- **Run Custom Action parameters (`getDefinedAction`)** — `doActPage` shows one
  parameter at a time: `cpType<P>.<N>` (number/decimal/string), then `cpVal<P>.<N>`
  (text), or `uVar<P>.<N>` (bool) and `xVar<P>.<N>` (hub variable; number and
  decimal only). Changing the type to string hides `uVar` but keeps a stored `true`,
  and the command then runs without that parameter (live). `<P>` is the
  parameter's number, counted in state `paramNdx.<N>`. State `paramsDone` is one
  flag for the whole rule: while it is true a new action hides `cpType1.<N>` and
  shows only the button `moreParams`, which raises the counter, so a later action
  built in the page starts at 2. A new parameter closes on the render after its
  value lands. Writing the number to setting `editParam` reopens a stored one,
  which closes on button `doneParams`; writing it to `delParam` deletes one and
  leaves a gap. Both lists label each parameter with its value, a lock code
  included. The page names its Cancel and Done buttons both `actionDone`.
- **Disabled actions (RM 5.1, fw 2.5.2)** — the per-row Disable button on
  `selectActions` (Rule-5.1) / `selectActionsX` (Button Rule-5.1, whose root page
  is also named `selectActions` but carries no `disable<N>` buttons) is button
  `disable<N>`, where N is the action's INDEX — the same number as the row's
  `cut<N>` / `chkBox<N>` / `I<N>` buttons and its `<N>.0.false` edit (`doAct`)
  button — not its row position (after `removeAction` of index 2 on a 3-action
  rule the rows are `disable1`, `disable3`; there is no `disable2`). The
  `settings[disable<N>]` input stays `""`; the state lives in RM app state as
  `disabledActions` / `disabledTriggers` (lists of index strings, served by
  `/app/ruleBuilderJson/<id>`), NOT in `settings`. Its `submitOnChange` div's `title` flips between `Disable
  Action` (icon `he-checkbox-unchecked`) and `Enable Action` (`he-checkbox-checked`).
  The row text is wrapped in an italic status span — `<span style='color:red'><i>Notify ...</i></span>`
  on fw 2.5.2, `<span class='text-hubitat-danger'><i>…</i></span>` on fw 2.5.3, which swapped every
  inline status color for a theme class (`text-hubitat-danger` / `-success` / `-warning`,
  `text-color` for a condition's current-value span) — on both the `mainPage` actions
  paragraph and the `selectActions` row (`data-stateAttribute='doAct'` div); a live
  action is plain text. The table header's legend uses
  the same markup around the literal `Disabled Action(s)`, and the trigger table's around
  `Disabled Trigger(s)` (pluralized by count); `*BROKEN*` is a status span but not italic. Clicking `disable<N>`
  via `/installedapp/btn` (no `stateAttribute`) TOGGLES it (live-verified; a second
  click re-enables, and a click on a nonexistent `disable<N>` still reports
  success). A `hub_set_rule(operation:'form')` control is what clicks it; `hub_get_app_config`
  lists rows only while RM's state lists a disabled one (or, when that state cannot be read, from the
  page alone), taking each row's text from RM's own red or danger-classed italic span, so italic HTML
  in a user's action text does not count: on a Rule Machine rule, a paragraph that holds disabled rows
  is returned as `{text, disabled: [<row text>...]}` (the `Disabled Action(s)` / `Disabled Trigger(s)`
  legends are excluded).
- **String `*contains*` comparator** — for a STRING-typed variable or a
  free-valued Custom Attribute, the comparator field (`RelrDev_<N>` on the
  condition wizard, `ReltDev<N>` on the trigger row) offers `=`, `≠` (the
  U+2260 glyph, NOT ASCII `!=`), `*contains*`, `*changed*`. The
  contains value is the literal asterisk-wrapped `*contains*` (written verbatim,
  not bare `contains`). There is NO "does not contain"/"starts with"/"ends
  with" — negation is the `not<N>` toggle + `*contains*`. A numeric variable
  gets numeric comparators instead.

## Vue SPA (`vue-hub2.min.js` and its chunks)

The production Vue 3 SPA. Notable groups: app/driver/library editor, devices,
**Visual Rules Builder** (1.0 and 2.0), dashboards, Z-Wave/Zigbee/Matter/Thread
admin, hub/system (backup, hub mesh, variables, modes, onboarding).

**The SPA is code-split.** `vue-hub2.min.js` is the shell: it keeps the routes and
the chunk-id → filename map (the `.u=function(e)` map, `"js/vue-hub2-" + {…}[e] +
".min.js"`), and most component bodies are in lazily-loaded chunks; the shell keeps
a few, such as the reboot dialog and the backup download. **Use the device
chunks for device contracts, the VRB 2.0 chunk for that editor, the page's own
chunk for any other page, and the shell for routing.** To find which chunk holds an
endpoint, grep the folder for its path. The three `ruleBuilder20*` endpoints do not
appear in the shell itself.

**There are TWO Vue builder components with different wire formats** behind one
user-facing app type ("Visual Rules Builder" parent; children are hidden type
109, type string "Visual Rule Builder"):

- **`VisualRuleBuilder`** (v1.1) — the older when/then/else node-list editor (1.0
  rules). Wire format: `{whenNodes, thenNodes, elseNodes}` via
  `GET/POST /app/ruleBuilderJson/<id>` (the POST answers 405 on 2.5.3.158, so 1.0
  rules are read-only there). Its chunk is `vue-hub2-visual-rule-builder.min.js`,
  which on 2.5.3.161 no longer has the 1.0 AI-generate flow.
- **`VisualRuleBuilder20`** — a graph editor (`nodes`/`edges`) backed by
  `/app/ruleBuilder20Json/<id>`. **Live and OUT OF BETA on the 2.5.1 stable
  line** — it shipped 2.5.1.138 as "Visual Rule Builder 2.0 (beta)" and is now
  the format newly-created VRB rules speak on such a hub. Its component body is
  **not in the shell**: `vue-hub2.min.js` registers only the route, so grep the
  vendored chunk `vue-hub2-visual-rule-builder-20.min.js` for anything 2.0.
  A graph-format rule answers on `ruleBuilder20Json` and a classic rule does
  not (nor does a disabled 2.0 rule); on 2.5.1
  the hub additionally labels each child by version in `/hub2/appsList`
  `data.type` — `"Visual Rule Builder 1.0"` / `"Visual Rule Builder 2.0"`.

### VRB 2.0 graph schema (platform 2.5.1.181, read from the chunk + validator-confirmed)

**Hubitat publishes its own authoring guide for this format, and it is vendored
here as [`vrb2-authoring-guide.md`](vrb2-authoring-guide.md).** That file is the
authoritative catalog — every trigger / condition / action type with its exact
enum strings, required `config` keys, value formats, and the storage/activation
lifecycle. Read it before deriving any of that by hand. The hub serves the same
text over its built-in MCP server as the resource `hubitat://vrb2/schema`. What
follows is the shape of the document plus what the *builder* and the *validator*
do with it — the parts the guide does not cover.

#### The graph document

Every node is `{id, kind, type, config}` — `kind` is the CATEGORY, `type` the
variety within it, and all per-node fields live inside `config`. Config keys are
per-type and plural for device lists (`config.motionSensors`, `config.switches`),
never a generic `deviceIds`. Store device and mode **ids**, not names. The
document also carries a top-level `version`, which must be `1`.

- `kind: "trigger"` — `type` is the trigger variety (e.g. `"switch"`).
- `kind: "merge"`, `type: "triggerMerge"` — REQUIRED, exactly one. All triggers
  edge into it on port `next`.
- `kind: "decision"`, `type: "all"|"any"` (null defaults to `all`; `any` is OR and
  must carry at least one condition) — REQUIRED, exactly one.
- `kind: "merge"`, `type: "branchMerge"` — optional, at most one. The builder emits it
  only when `commonActions` is non-empty, but the hub ACCEPTS one with nothing after
  it (live-verified 2.5.1.181: both branches → `branchMerge`, no tail, validates and
  activates).
- `kind: "action"` — `type` is the action variety (e.g. `"turnOff"`).

**Conditions are not nodes.** They nest inside the decision as
`decision.config.conditions`, an array of `{id, type, config}` — note there is
**no `kind`** on a condition. An empty array means unconditional.

Edges: `triggers -> triggerMerge (next)`, `triggerMerge -> decision (next)`,
`decision -> then-chain (true)`, `decision -> else-chain (false)`, and each chain
links onward on `next`, optionally terminating at the `branchMerge`. A
`branchMerge`, when present, chains onward on `next` through the common actions.

#### The builder's editor model + compose/decompose

The Vue builder does not edit the graph directly. It holds a flat **editor
state** and converts in both directions with two pure functions in the chunk.
Anchor them by content — the file is one minified line, so line numbers are
meaningless; `grep -o` for the strings below:

| Function | Direction | Grep anchor |
|---|---|---|
| decompose (`ln(graph)` on 2.5.3.161) | graph → editor | `The rule must contain a trigger merge and an AND/OR decision.` |
| compose (`cn(editor)` on 2.5.3.161) | editor → graph | `Unsupported decision type` |

The one-letter names change with every build; the anchor strings do not. The editor state is
`{triggers, conditions, decisionType, thenActions, elseActions, commonActions, structureIds:{triggerMerge, decision, branchMerge}}`.
Compose emits nodes in the order `triggers`, `triggerMerge`, `decision` (carrying
`config.conditions`), `thenActions`, `elseActions`, then — only when
`commonActions` is non-empty — `branchMerge` and the common actions. Default
structure ids are `trigger-merge`, `decision`, `branch-merge`, suffixed `-1`,
`-2` on collision. A chain with an EMPTY list still emits its edge when there is
a terminal, so an empty else-branch yields `decision -> branchMerge` on port
`false`. Compose throws on an unsupported `decisionType`, and on `any` with zero
conditions; decompose additionally throws on a missing merge/decision, a non-action
node in an action chain, and an action cycle.

**Dialog → config mapping.** A dialog node and a graph node are the same object
minus five keys: `config` is the dialog node with `triggerType`/`actionType`
(which becomes the node's `type`), `description`, `deviceIds` and
`predefinedColor` removed. That is why a 1.0 dialog node maps 1:1 onto a 2.0
node.

#### What the validator rejects

Every POST is answered `success:true` and the document is **stored** even when it
fails validation — see *Save semantics* below. The errors come back in
`validationErrors`, which makes the endpoint a usable oracle when the schema
shifts again. Messages observed on 2.5.1.181 (scratch rule, deleted after):

- Wrong enum value — *"Node 't1' config.triggerCondition must be one of
  beforeSunrise, sunrise, afterSunrise, beforeSunset, sunset, afterSunset"*,
  *"Node 't1' config.switchEvent must be one of Turns on, Turns off, …"*
- Unknown type — *"Condition 'c1' has unsupported type 'bogusCondition'"*,
  *"Action node 'a1' has unsupported type 'bogusAction'"*
- A 1.0-shaped node inside a graph — *"Node 't1' config must be an object"*,
  *"Node 't1' has unsupported kind 'null'"*
- Topology — *"Rule must contain at least one trigger node"*, *"Rule must contain
  exactly one triggerMerge node"*, *"Rule must contain exactly one decision
  node"*
- A wholly non-conforming document — *"The rule is not a Visual Rule Builder 2.0
  schema version 1 document."*

**Gotcha: `sunriseSunset` (trigger) and `timeIsBetween` (condition) key their
choice on `triggerCondition`, not `condition`** — the dialog's key survived into
the schema. Accepted `timeIsBetween` configs are
`{triggerCondition:"specificTimes", startTime:"0700", endTime:"2200"}` and
`{triggerCondition:"sunriseToSunset"|"sunsetToSunrise"}`.

**Read shape, live-verified 2.5.1.181:** the loader prefers the hub's parsed
`graphDocument` over re-parsing the `ruleJson` string
(`n.graphDocument||(a?JSON.parse(n.ruleJson):null)`), and the MCP server reads
the same way — so a rule can be read in full even when `ruleJson` is blank.

#### Save semantics — stored vs activated

Storage and activation are separate. The hub stores the submitted text in the
app's `state.ruleJson`, then parses and validates it; subscriptions, schedules
and the runtime graph are activated **only if validation succeeds**. So an
invalid document is kept as an **inactive draft** — `storedSuccessfully:true`,
`activatedSuccessfully:false` — and the rule stops running rather than
continuing on an older graph. Device references are registered with Hubitat's
"in use by" tracking even when another error blocks activation. The serialized
document is capped at 100,000 UTF-8 bytes; an oversized one is rejected before
any state changes.

Treat `storedSuccessfully`, `activatedSuccessfully`, `validationIssues`
(`[{nodeId, field, message}]`), `referencedDeviceIds`, `graphDocument` and
`runtimeGraph` as **optional on the wire** — read them when present, never
require them.

Paused rules: the hub appends the literal constant
`" <span class='text-red'>(Paused)</span>"` to the rule's name in the app list
(`/hub2/appsList`, `/installedapp/json/<id>`). The builder read's `name` is the
plain name even while paused (observed 2026-12-23, platform 2.5.3.158; earlier
2.5.3 builds decorated it). Names are raw
strings: remove that exact suffix only from an app-list name of a paused rule,
because stripping arbitrary HTML or decoding entities corrupts literal user text.

#### AI generate (2.0)

The 2.0 dialog has its own AI path, distinct from the classic 1.0 one:
`POST /app/ruleBuilder20GenerateRule` with a JSON body `{appId, prompt, roomId?}` →
`{success, graphDocument | ruleJson, message}`. The builder prefers
`graphDocument` and falls back to `JSON.parse(ruleJson)`, then feeds the result
straight through decompose into the editor without saving; Save then makes the ordinary
`POST /app/ruleBuilder20Json/<id>`. An MCP client writes the document itself, so the server
calls that save endpoint and not the generator. A failure surfaces as
`success:false` plus `message`. Prompt suggestions come from
`GET /app/ruleBuilder20Suggestions`.

#### The hub's own MCP server — VRB 2.0 surface

Hubitat's built-in **AI Connector Integration** app ships an MCP server at
`/mcp` that authors VRB 2.0 by handing the LLM the raw graph document plus the
authoring guide. It answers only after the owner adds that app and enables it (`/mcp` is 404
until then) and only with its own bearer token, so the MCP server cannot rely on it. It also
adds no other way in: `hubitat_vrb2_get_rule` returns the same JSON as
`GET /app/ruleBuilder20Json/<id>`, `hubitat_vrb2_create_rule` answers with the same verdict fields
as the `POST`, and `hubitat_vrb2_validate_rule` (check without storing) is the rule app's own
`validateRuleJson(json)` method, which has no `/app/ruleBuilder*` route but which an app can call on the
rule's handle (`getChildAppsByParentId(parentAppId)`), as `hub_set_visual_rule` does before it saves. It
returns `valid`, `validationErrors` and `validationIssues`, works on a paused or never-saved rule, answers
null on a disabled one and changes nothing stored (observed 2026-12-23, platform 2.5.3.158). Its surface (live-read on 2.5.1.181, unchanged on 2.5.3.158):

| Tool | Arguments |
|---|---|
| `hubitat_vrb2_list_rules` | none — ids, state, and an optimistic revision token per rule |
| `hubitat_vrb2_get_rule` | `ruleId` — full graph document, validation status, run-rule targets, revision token |
| `hubitat_vrb2_validate_rule` | `ruleId`, `document` — validates without storing or activating |
| `hubitat_vrb2_create_rule` | `name`, `document`, `allowSensitive` (all required) |
| `hubitat_vrb2_update_rule` | `ruleId`, `document`, `expectedRevision`, `allowSensitive` required; `name` optional |

Resource: **`hubitat://vrb2/schema`** (`text/markdown`) — the authoring guide,
vendored here as `vrb2-authoring-guide.md`.

Two behaviours worth copying. Writes are gated on an explicit
`allowSensitive: true` rather than a bare call, and updates take an
`expectedRevision` from the most recent `get_rule` for optimistic concurrency.
Its own tool text tells the model that **invalid documents remain stored as
inactive drafts** — the same draft semantics described above, surfaced to the
caller rather than hidden.

## Rule Machine line text

Rule Machine 5.1's own methods on the rule app (`getAppByAppId`-style handle), checked live on 2.5.3.149:

| Method | Returns |
|---|---|
| `thisActionLabel(id)`, `conditionLabelN(id, trigger)` | One line's current text. `trigger` is `true` for a trigger, `false` for a condition. A condition or trigger whose device is gone draws as an empty string; an action that uses it, or whose own device or variable is gone, carries a `**Broken …**` status span. A condition or trigger on a deleted variable keeps its text, and one compared to a deleted device draws `null` for it; neither is marked. An action's indent follows the actions drawn before it. |
| `triggerLabel()`, `conditionLabel()`, `actionLabelText()` | Every line of that kind, one per line; `''` when there are none. A row whose device is gone carries a `**Broken …**` status span. |
| `actionLabel()` | The actions page's whole table. `null` while that page is left on its Disable or Enable Actions view, even once no action is disabled. |

- A row's text does not say whether the row is complete: `Rule paused` with no state draws `is running`, and `Between two times` with no end draws `Time between Sunrise`. The page's `hasAll` button (Done with this condition, trigger or wait event) does: it is drawn only once the row is complete (live).
- Markup is a `<span>` (markers, live values, results) or `<i>` (a disabled action). Names and typed text are not escaped, so a device named `Fan <Office>` comes back with its brackets.
- With Display current values on, the text carries the live value in a span of its own (`(<span …>off</span>)`, `<span …> FALSE</span>`), so it changes on device events.
- `actionLabel()` rebuilds `state.inUseConds` from nothing; `thisActionLabel` and `actionLabelText` only add to it.
- Deleting action N (`state.delAct`, or the Actions page's own button) removes every setting ending in `.N`. Triggers have their own numbers, so this also removes `isCondTrig.N` and `condTrig.N` of a Conditional Trigger N, which then fires whether or not its condition is true (live). A button click leaves `delAct` set until the Actions page next renders, and that render removes the same settings again.
- On a disabled rule every one of these returns `null`.

## Endpoints discovered

| Endpoint | Notes |
|---|---|
| `POST /app/saveOrUpdateJson` | `{id, source, version}` (app); same shape for `/driver/` and `/library/` |
| `GET/POST /app/ruleBuilderJson/<id>` | Serializes the raw state of ANY installed app (classic RM rules return their compiled state: `broken` flag, `eval`/`parens`/`predCapabs`, and each condition, trigger and action line's text as saved when the line was last edited, so stale after a device rename; see *Rule Machine line text*) and returns `{}` for nonexistent ids. ALSO the **classic Visual Rule read endpoint** (its `POST` was the 1.0 save and answers 405 on platform 2.5.3.158, where 1.0 rules are read-only): for a classic-format VRB rule, `GET` returns `{name, rulePaused, whenNodes, thenNodes, elseNodes, promptHistory}`; the builder's `POST` body is `{name, rulePaused, whenNodes, thenNodes, elseNodes}` (the UI never posts `promptHistory` back — the hub retains it). Only the `whenNodes`+`thenNodes` shape identifies a classic VRB rule. The MCP server refuses 1.0 rules (see `migrationPicker` below). Read by the Visual Rule tools for a disabled 2.0 rule, and by `hub_get_rule`'s health for a rule's compiled state (shape-check: a non-empty map that carries `broken`, or carries `capabstrue`/`capabsfalse` maps without it). **`broken` lag (verified fw 2.5.0.143, again on 2.5.3.123):** after a rule's trigger, condition and action devices are deleted, the compiled `broken` boolean stays `false` until the rule's page renders, and rendering the main page runs Rule Machine's page code, which rewrites the rule's state (clears the editor's in-progress keys, resets `capabDone`/`setDisabledActs`/`copyL`, rewrites the label). So `hub_get_rule`, `hub_set_rule`'s read and its update pre-check never render: a Rule Machine 5.1 rule or Button Rule answers `broken` from its own `Boolean broken()` method, called on the child-app handle, which needs no render but stores its answer in `state.broken` (false -> true once a device is gone, so this endpoint then reads `broken:true` too); this endpoint's `broken` is used only for older rule types. Deleting a trigger device does not rename the rule at once: its name in `/hub2/appsList` and on the Automations tab gains `*BROKEN*` only once its page is opened (live, C-7), while `broken()` already answers `true`. A condition whose device was deleted is marked on the page (`IF (**Broken Condition**)`), and by the rule's `triggerLabel()`/`conditionLabel()`/`actionLabel()` methods, which return the page's text without rendering it (they do rebuild `state.inUseConds`; on a C-7 that was the only state they changed), but `broken()` and the name stay unbroken. `state.inUseConds` is Rule Machine's own list of the conditions in use, built by its label code (the condition-delete check reads it). With Required Expression on (`useST`), `eval['0']` is absent at first and `[]` once its page has been opened; Rule Machine then runs the rule as if it had none. A half-built one (`[id, 'AND']`) keeps the rule from running (live). While a saved action's editor is open the state also keeps some of `hasDevice`, `hasCondition`, `editIf`, `hasWhileRule`, `needRuleButtons` and `needWaitButtons`, and Rule Machine draws the next action as part of that one until they are removed (live). The same body carries the rule's whole app state, including `stopped`, `private` (the private boolean: the string `'true'` on a new rule, a Boolean once set), `disabledActions`, `allLocalVars`, `actionList`, `actions`, `eval` and `capabstrue`/`capabsfalse`. |
| `GET/POST /app/ruleBuilder20Json/<id>` | Visual Rule Builder 2.0 (graph) rule — read+write. `ruleJson` is a **JSON STRING** (double-encoded graph); the builder posts it pretty-printed. `GET` → `{name, rulePaused, ruleJson, validationErrors}` plus, on 2.5.1, `ruleApps` (`[{id,label}]` — the `runRule` action's eligible targets) and `promptHistory` (last 5 AI prompts). `POST {name, ruleJson}` responds `{success?, name, ruleJson, validationErrors, errorMessage}` — treat the save as accepted unless `success === false`. **On 2.5.1 the POST response additionally carries `storedSuccessfully`, `activatedSuccessfully`, `storageError`, `activationError`, `validationIssues` (`[{nodeId, field, message}]`), `referencedDeviceIds`, `deviceTrackingError`, `graphDocument` and `revision`; the GET carries `revision`, `validationIssues`, `referencedDeviceIds`, `ruleApps`, `promptHistory`, `graphDocument` and `runtimeGraph` (null when nothing is active) — but NOT `storedSuccessfully`/`activatedSuccessfully` (live key list, 2.5.1.181). `revision` is the SHA-256 of the stored `ruleJson` (an empty rule reads back `e3b0c442…`, the empty-string digest) — the same optimistic token the hub's own MCP server takes as `expectedRevision`. All OPTIONAL on the wire; read them when present, never require them.** A POST answers `success:true` and STORES the document even when validation fails: that is the **inactive-draft** contract (`storedSuccessfully:true` + `activatedSuccessfully:false`), so a save succeeding does NOT mean the rule is running — see the VRB 2.0 schema section. Answers `{success:false, message:"Internal error occurred"}` (HTTP 200) for ANY id that is not an enabled 2.0 rule (nonexistent, RM, 1.0 or disabled alike; older firmware said "Rule builder instance not found"), so test `success`, never the text. A paused rule keeps its `runtimeGraph`, and its save answers `activatedSuccessfully:true`. The MCP server's `hub_set_visual_rule` checks the document with `validateRuleJson` first, makes this one POST per save, and reads its verdict from the answer, with no read-back: `stored` = `storedSuccessfully` when present, else `success !== false`. `validationErrors` is also the graph Visual Rule's health signal — `hub_get_rule` reports `health.broken=true` when it is non-empty (the VRB equivalent of RM's `broken` boolean). |
| `GET  /app/createVisualRuleBuilder20Rule` | The builder's 2.0 create since platform 2.5.3.158: 302 to `/app/ruleBuilder20/<id>`. It adds the Visual Rules Builder app first on a hub without it; the new rule is named `New rule`. `hub_set_visual_rule` creates every rule this way (observed 2026-12-23) |
| `GET  /installedapp/configure/<parentId>/mainPage/migrationPicker` | The 1.0 builder's **Migrate to 2.0** button (platform 2.5.3.158). The parent app's page lists the 1.0 rules by id in the enum input `migrationRule`; after review it makes a paused 2.0 copy and keeps the original. The migration submit was not probed, and no JSON convert route was found |
| `GET  /installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/<parentId>` | Creates a new Visual Rule Builder 2.0 child under the Visual Rules Builder parent and answers 302 to `/installedapp/configure/<newId>`; the builder's own create above needs no parent id. The older `GET /app/createVisualRuleBuilderRule` answers 404 on platform 2.5.3.158 (observed 2026-12-22 on a C-7), so nothing calls it. On a hub without the Visual Rules Builder parent, `GET /installedapp/sysApp/Visual Rules Builder` installs it (observed the same day). In the hub UI on that platform the parent is added under Automations > Add Automation, not under Apps > Add built-in app. |
| `GET  /app/ruleBuilderPause/<id>/<true\|false>` | Pause/resume a Visual Rule — boolean rides in the path → `{success}`. Shared by BOTH builders: the 2.0 chunk calls the same path |
| `GET  /app/ruleBuilderRun/<id>` | Run a Visual Rule 2.0 now → `{success, message?}`. The builder's "run rule" button; conditions still select the action branch. The classic (1.0) builder has no run button: on a 1.0 rule this answers `success:true` while the rule logs `MethodSelectionException … runActions()` |
| `GET  /app/ruleBuilderGenerateRule?appId=&prompt=` | VRB AI generate (Gemini cloud) → `{success, whenNodes, thenNodes, elseNodes}`. Query params `appId` + `prompt`. Returned `{success:false, message:null}` (HTTP 200) when cloud Gemini was unconfigured. NOT folded into an MCP tool (issue #257): the success body is the 1.0 node structure, which the hub no longer saves. No script the hub serves on 2.5.3.161 references it |
| `GET  /app/ruleBuilderSuggestions` | Prompt suggestions for the classic (1.0) VRB AI-generate dialog. No script the hub serves on 2.5.3.161 references it |
| `POST /app/ruleBuilder20GenerateRule` | VRB **2.0** AI generate — a JSON body `{appId, prompt, roomId?}` (NOT the 1.0 query-string form; the MCP server does not call it) → `{success, graphDocument\|ruleJson, message}`. The builder prefers `graphDocument` and falls back to `JSON.parse(ruleJson)`, loads it into the editor, and does NOT save it; `success:false` carries `message` |
| `GET  /app/ruleBuilder20Suggestions` | Prompt suggestions for the VRB **2.0** AI-generate dialog, which requests it with `?roomId=<id>` — a JSON array of prompt strings (five on a C-7 on 2.5.3.161, without a room; `[]` on 2.5.1.181) |
| `GET  /hub2/vrb/devices` | The VRB 2.0 device picker feed and the **successor to the removed `/device/listWithCapabilities/json`** — a flat JSON array of `{id, label, capabilities[], temperature, lightEffects, supportedFanSpeeds, buttonCount}` (the last four null unless the device has them; `lightEffects` is a JSON STRING of an id→name map). Live-probed on 2.5.1.181. Read-only and capability-bearing, and it returns the FULL flat inventory — 127 entries against 127 nodes in the `/hub2/devicesList` tree on the probed hub — so unlike the Groovy device model it is not authorization-scoped. **`hub_list_devices` reads it for capabilities and `buttonCount` only** (`capabilityFilter`, `fields` naming `capabilities` or `buttonCount`, `format='context'` and the context resources; `buttonCount` is the `numberOfButtons` value, or 1 when unset, for a device with a button capability), keyed by id onto the `/hub2/devicesList` inventory; it never supplies inventory. When it cannot be read, or lists no device beside a populated page, the response says `capabilitiesUnavailable: true` and `capabilityFilter` matches nothing. The `hub_update_mcp_settings` `selectedDevices` validation uses the `/hub2/devicesList` tree alone |
| `GET  /device/listWithCapabilities/json` | **Removed in platform 2.5.1.173 and later (404; confirmed on .173, .174 and .181).** Before that: all-hub device list with capabilities (`id`, `label`, `capabilities`) — fed the VRB device pickers AND `hub_list_devices` `scope='all'`. `hub_list_devices` no longer reads it on any firmware: inventory comes from `/hub2/devicesList` (below) and capabilities from `/hub2/vrb/devices` (above) |
| `GET  /hub2/devicesList` | All-hub device INVENTORY as a parent/child tree: `{devices: [{key, data: {id, name, secondaryName, ...}, children: [...]}]}` — `data.name` is the user-facing label, `secondaryName` the device's own name field (shown under the label; empty when unset) and `type` the driver name (verified live on 2.5.2.135); child devices nest under their parent's `children`. Carries NO capabilities. On firmware 2.5.1.181, each data node also carries lastActivity (offset timestamp or null), roomId/roomName, disabled, and currentStates. A read-only probe returned 127 nodes in 675 ms, with lastActivity present on every node (one null); these fields permit bulk health and room reads without per-device fullJson requests. Every node carries all of these: `disabled` is always a boolean, `roomName` a string (empty for no room), `lastActivity` a key even when null, and `currentStates` a list (empty when the device has none). Each node also carries `isOrphan`, `user` (user-installed driver), `defaultCurrentState`, `hubMesh` (Hub Mesh sharing on), `homekit` (exposed to HomeKit while that integration is on), `showOnHome`, `dashboardTypes`, `defaultIcon` and `remoteDeviceUrl` (empty unless linked); `hub_list_devices` returns them through `fields` as `orphan`, `user`, `defaultCurrentState`, `meshEnabled`, `homekit`, `showOnHome`, `dashboardTypes`, `defaultIcon`, `remoteDeviceUrl`. It is the ONE inventory source of `hub_list_devices` (every scope), `hub_get_room(roomId)`, `hub_get_info`'s reachable count under the allowlist bypass and the context resources: the tree is flattened depth-first (children after their parent) in one read; a node without a `data.id` fails the read as a shape error; a read failure is a structured retry error (no per-device fallback); an entry whose `lastActivity` does not parse is excluded from the activity filters and named in `metadataUnavailableIds` |
| `GET  /device/listJson?capability=<cap>` | Classic `dynamicPage` device-input picker feed (`appUI.js` `$.getJSON("/device/listJson",{capability:…})`) — a capability-filtered device list. The MCP server reaches the same data via `/device/fullJson` + `hub_list_devices`; this is the older classic-engine path, distinct from the Vue `listWithCapabilities/json` above |
| `GET  /hub/zwave/getChildAndRouteInfoJson` | Z-Wave mesh route map — `{nodes, connectors}` (per-node route/neighbor graph). Read-only. Feeds `hub_get_radio_details(includeTopology=true)` |
| `GET  /hub/zigbee/getChildAndRouteInfoJson` | Zigbee mesh route map — `{children, neighbors, routes}` (routes carry `status`/`age`/`nextHopId`). Read-only. Feeds `hub_get_radio_details(includeTopology=true)` |
| `GET  /hub/zwaveTopology` | Z-Wave route table as an HTML table (about 50 KB with 40 nodes, coloured cells with no text). Not used: the JSON route map above carries the routes |
| `GET  /hub/matterDetails/json` | Matter fabric + commissioned-device details — `{enabled, installed, networkState, ipAddresses, fabricId, devices[]}` (each device: `nodeId`, `online`, `dni`, `id`, `uniqueId`, `manufacturer`, `model`, `name`, `ipAddress`). It also carries `available` (whether the hub offers Matter; the page reads `available !== false`, and a C-7 answered `true`), `enabledByPreference`, `installInProgress` and `rebootRequired` (the page asks for a restart only while it is true; `false` throughout an enable and a disable on a C-7). Read-only. Feeds `hub_get_radio_details(radio='matter')` and the `rebootRequired` that `hub_call_matter` enable/disable return |
| `GET  /hub/threadDetails/json` | The hub's Thread page (separate from Matter). On 2.5.3.149, a C-7 without a Thread chip and Thread disabled answers `{"enabled":false,"threadRcpDetected":false,"threadRcpVersion":null,"zigbeeEzspDetected":false,"runtimeInstalled":false,"ready":false,"matterEnabled":false,"matterOnline":false,"running":false,"otbrRunning":false,"threadInterfacePresent":false,"otbrLeader":false,"otbrAttached":false,"threadState":"unknown","threadChannel":null,"defaultThreadChannel":25,"threadChannelChangeDelayMs":300000,"threadChannelChangeInProgress":false,"threadChannelChangeRemainingMs":0,"requestedThreadChannel":null,"borderRouterDataset":null,"borderRouterDatasetConfigured":false,"threadMatterDevicesPresent":false,"threadNetworkResetWarningRequired":false,"backboneInterface":"eth0","status":"Disabled","lastStateUpdated":0,"borderRouterDiscoveryRunning":false,"borderRouters":[],"borderRouterDiscovery":{"running":false,"lastScanCompletedAt":0,"lastScanServiceCount":0,"lastScanError":"","borderRouterCount":0},"extraBreadcrumb":"Thread details"}`. Read-only. Feeds `hub_get_radio_details(radio='thread')` (`threadData`, passed through unchanged except that a non-null `borderRouterDataset`, which holds the network key, is masked when credentials are redacted; every `hub_call_matter` thread_ action and Thread reset `response` is masked the same way) |
| `GET  /hub/thread/borderRouters/json` | Starts a border-router discovery on each GET and answers `{"running":false,"discovery":{"running":true,"lastScanCompletedAt":0,"lastScanServiceCount":0,"lastScanError":"","borderRouterCount":0},"borderRouters":[]}` (2.5.3.149, C-7 without a Thread chip); each router's `ipAddress` is what `network/import` takes. Feeds `hub_call_matter(action='thread_discover_border_routers')`; `hub_get_radio_details(radio='thread')` does not call it, since `/hub/threadDetails/json` already carries `borderRouters` and `borderRouterDiscovery` |
| `GET  /hub/thread/enable/<bool>` (UI confirm "Enable/Disable Thread now?") · `GET /hub/thread/network/create[?channel=N]` · `POST /hub/thread/channel` JSON `{channel}` · `POST /hub/thread/network/import` JSON `{ipAddress}` · `POST /hub/thread/network/detach` JSON `{}` · `GET /hub/thread/createLogSnapshot` | The Thread page's writes: enable/disable, create a network (optional channel), change channel, import a network from another border router, detach, and a log snapshot. Enable/disable answers `{"success":true}`. Every route refuses with HTTP 200 `{"success":false,"error":"<text>"}`; texts captured on 2.5.3.149 (C-7, no Thread chip): `Thread is disabled`, `Thread channel must be between 11 and 26`, `Border router IP address is required`, `Log snapshot script not found.`, `Local hub identity verification failed: missing or unreadable identity file: ...`. Success shapes captured on simulated Thread radios: `network/create`, `channel` and `network/detach` answer the Thread details map with `success: true` (`threadChannelChangeDelayMs` and `otbrAttached`, false while still attaching, among its keys; the tool returns the delay only when present); `network/import` answers `{success, exporterHubUid, exporterModel, exporterSerial, threadState, otbrAttached, status}`. The page shows Create (with border router discovery) only while `enabled` is true and `borderRouterDatasetConfigured` false, and disables it while `otbrRunning` is false; a hub with `threadRcpDetected: false` and status `Not Started` still answered `network/create` with success. Feed the `hub_call_matter` thread_ actions, which read any reply that is not a JSON object as a refusal and reports a success as accepted, not done |
| `GET  /hub/thread/borderRouters/start` · `GET /hub/thread/borderRouters/stop` | Start and stop the border-router discovery (POST answers 405). Start answers `{"success":true,"running":true,"discovery":{...},"borderRouters":[]}`; stop answers `{"success":true,"running":false}` (2.5.3.149, C-7 without a Thread radio). Not called by the Thread page, which starts a discovery through `/hub/thread/borderRouters/json`. Stop feeds `hub_call_matter(action='thread_stop_discovery')` |
| `POST /hub/thread/network/export` JSON | Hub-to-hub half of a network import: the joining hub sends its identity document and receives the network dataset. `{}` answers `{"success":false,"error":"Requester identity document is required"}`; GET answers 404. The joining side is `/hub/thread/network/import`, so no tool calls this route |
| `GET  /hub/thread/pair?setupCode=` | Registered with the Matter routes: commissions a Matter-over-Thread device over Bluetooth and answers the new node id as plain text, `0` when pairing did not start (a hub without a Thread radio answers `0`; POST answers 405). The hub's Matter page never calls it: it pairs every device, Thread ones included, through `/hub/matter/pairWithNetworkCredentials`, which is what `hub_call_matter(action='pair')` uses. No tool calls this route |
| `POST /hub/thread/network/reset` JSON `{}` | Creates a new Thread network in place of the hub's current one; the page warns "Reset will create a new Thread network. You will need to factory reset existing Thread devices and add them again." `vue-hub2-thread-info.min.js` calls it (`resetThreadNetwork`) from a Reset button that it shows in place of Detach while `threadNetworkResetWarningRequired` is set, and disables while `otbrRunning` or `borderRouterDatasetConfigured` is false (the Reset button itself is shown only while `enabled`); the page offers Create only while `borderRouterDatasetConfigured` is false. Answers the Thread details map, or `{"success":false,"error":...}`. Feeds `hub_call_destructive_ops(target='thread', action='reset')` (`confirm`-gated), which counts a JSON refusal (`success:false` or `error`) as a refusal and any other JSON object as accepted; an answer that is not a JSON object, or no answer, leaves the outcome unknown, to be checked in `hub_get_radio_details(radio='thread')` |
| `GET  /hub/networkTest/traceroute/<ipv4>` | Hub-side traceroute — returns the **plain-text** route table (synchronous; sub-second to a reachable host, up to ~30s when intermediate hops are unreachable). Host rides in the path; the endpoint itself accepts free-text, so `hub_get_device_health` validates the arg as a dotted-quad IPv4 literal at the tool layer (hostnames rejected there). Read-only. Feeds `hub_get_device_health(tracerouteHost=<ipv4>)` |
| `GET  /hub/networkTest/ping/gateway` | Hub-side ping of the hub's own default gateway, as the Network Test page runs it — returns the **plain-text** ping log (synchronous). Read-only. Feeds `hub_get_device_health(pingGateway=true)` |
| `GET  /hub/zwave/healthStatus` · `/hub/zigbee/healthStatus` | Plain-text `true`/`false`: the same value as the `healthy` key in `/hub/zwaveDetails/json` / `/hub/zigbeeDetails/json` (checked on 2.5.3.149 with both radios off). Read-only. Not used: `hub_get_radio_details` already returns `healthy`. |
| `GET  /hub/zwave/getFailedNodes` · `GET /hub/zwaveRssi` · `GET /hub/zwave/failedNodeCheck` | Legacy Z-Wave stack. `getFailedNodes` answers a node list (`[]` with none failed; HTTP 500 with an HTML error page while Z-Wave is disabled or on Z-Wave JS); `zwaveRssi` the background noise per channel, `{"Channel1":"-109","Channel2":"-111","Channel3":"-111"}`, or the plain text `No Report` before a reading exists (returned as the hub sends it); `failedNodeCheck` starts a failed-node check and answers a 302 to `/hub/zwaveInfo` with no body (500 on Z-Wave JS). The first two feed `hub_get_radio_details(includeStatus=true)` as `status.failedNodes` / `status.backgroundRssi` (legacy stack only); the check feeds `hub_call_zwave(action='failed_node_check')` |
| `POST /hub/zwave/pingNode` form `{zwaveNodeId}` | The ping button of the legacy Z-Wave page (legacy stack). On 2.5.3.158 (legacy stack, node 5 absent) it answers HTTP 200 with an empty body, so the reply does not say whether the node answered. Feeds `hub_call_zwave(action='node_ping')`, which is refused on Z-Wave JS |
| `GET  /hub2/chart/getDevicesAndAttributes` · `/hub2/chart/getHomePageCharts` · `/hub2/chart/data?deviceId=<id>&attribute=<name>` | Charts page data. `getDevicesAndAttributes` lists chartable devices and attributes; `getHomePageCharts` the saved home-page charts (`[]` when none); `data` returns `[{date, value}]` for one device attribute: without `deviceId` and `attribute` it returns `[]`, and with them the full series whatever else is passed (other params such as `deviceIds`, `id`, `timeRange` are ignored). On 2.5.3.149 the points equal the device's event history for that attribute, so MCP does not expose charts; use `hub_list_device_events`. |
| `GET  /hub/networkTest/speedtest` | Hub-side WAN download speed test — returns the **plain-text** `wget` log incl. the measured download speed (synchronous; a few seconds on a fast link, longer on slow ones — the tool allows up to 90s). The log itself reveals the source: a fixed 10 MB blob (`Length: 10485760`) from `hubitat-public-files.s3.us-east-2.amazonaws.com/speedtest.bin`, no caller input. Read-only. Feeds `hub_get_device_health(speedtest=true)` |
| `GET  /hub/zwaveDetails/json` · `/hub/zigbeeDetails/json` | Z-Wave / Zigbee radio details (`enabled`, region/`longRangeChannel`, `panId`, device map, `healthy`). Z-Wave `nodes` is a list of `{nodeId, ...}` with numeric node numbers, the hub's own node 1 first on the legacy stack (the page drops it); the region and long-range channel choices are hard-coded in the page (`regionOptions`, `longRangeChannelOptions` 255/0/1 in `vue-hub2-zwave-info.min.js`), not published by the hub. Zigbee `channels` and `powerLevels` are the values the page offers for `updateChannelAndPower` (`vue-hub2-zigbee-info.min.js`). The Zigbee details also carry the page's `show...` flags: `showReboot` and `showRebuild` (the page shows the radio Reboot and Rebuild buttons only while each is true; both `false` on a C-7), `showPowerSelection`, `showRebuildNetworkOnReboot` and `showInactiveDevicePing`. The Z-Wave details carry `zwaveJSInstallationValid` (the page's check that Z-Wave JS is installed: `true` on a C-7, `false` on a hub without it) and `supportsRadioReboot`. Read-only. Feed `hub_get_radio_details(radio='zwave'\|'zigbee')`, the `hub_set_zigbee` channel/power check and the `hub_get_radio_details` node check |
| `GET  /hub/zwave2/getNodeState?node=<id>` · `/hub/matterPairDeviceStatus?nodeId=<id>` | Per-node status — Z-Wave node state (plain text; `"Done"` idle) or, with `radio='matter'`, Matter commissioning status (`{initMap,deviceMap}`). Read-only. Feed `hub_get_radio_details(nodeId=<id>)` (radio-aware: matter→pair-status, else→nodeState) |
| `GET  /hub/zwaveRepair2Status` · `/hub/checkZwaveRepairRunning` · `/hub/getZwaveExcludeModeStatus` · `/hub/searchZwaveDevices` · `/hub/zwave2/antennaTestProgress` · `/hub/zwave/nodeReplace/status` · `/hub/zigbeeInfo/status` | Lifecycle status pollers — repair stage and the nodes pending and skipped, heal-running flag, exclusion status (`{"excluding":false,"elapsed":0}`; `/hub/zwaveExclude/status` carries only a message, empty when idle), join discovery (`userRequest` lists the S2 keys a joining device asks for, e.g. `{"type":"grantKeys","S2AccessControl":"true",...}`), antenna-test results (RSSI), node-replace progress (`/hub/zwave/nodeReplace/info` is an HTML page, not read), Zigbee network status (`{panId,extendedPanId,networkState}`). Read-only. Feed `hub_get_radio_details(includeStatus=true)` |
| `GET  /hub/matterLogs/json` | Matter chip-tool logs (`{text}`, ANSI). Read-only. Feeds `hub_get_radio_details(radio='matter', includeLogs=true)` |
| `GET  /hub/zigbeeChannelScanJson` | Zigbee channel energy scan: each GET runs a fresh scan (about 20 seconds measured on a hardware hub; the UI says "about a minute" while it waits) and returns a list of rows (18-23 seen, covering channels 11-26; two overlapping scans each still listed all sixteen channels, with fewer rows; with Zigbee disabled the GET answers HTTP 500), each exactly `{allowingJoin, channel, extendedPanId, lastHopLqi, lastHopRssi, nwkUpdateId, panId, stackProfile}`. No stored result and no separate trigger; a GET overlapping a running scan returns partial data. Changes no settings. Feeds `hub_get_radio_details(includeChannelScan=true)` (a background snapshot read on a budgeted 2026-07-28 request; inline for other clients on the LAN; over the cloud relay a client without requestState continuation is refused before any scan starts) |
| `GET  /mobileapi/zwave/smartstart/list?t=<ms>` · `POST /mobileapi/zwave/smartstart/delete` (`{nodeDSK}`) · `POST /mobileapi/zwave/smartstart/add` (`{nodeQRcode, nodeName, nodeLocation}`) · `POST /mobileapi/zwave/smartstart/edit` (`{nodeDSK, nodeName, nodeLocation, grantKeys, bootMode}`) | SmartStart provisioning entries (`vue-hub2-smart-start.min.js` `saveSmartStartEntry`). The list answers `{items:[{dsk, ...}]}`. A QR code goes to `/add`; a DSK entry, new or changed, goes to `/edit`. `grantKeys` is a bitmask the page hard-codes (1 S2 Unauthenticated, 2 S2 Authenticated, 4 S2 Access Control, 128 S0) and `bootMode` 1 SmartStart or 2 Long Range (default 1); no route returns these choices. Every write answers `{status}` and the page counts only `"success"`. The page matches DSKs by their digits only and deletes by the listed entry's `dsk`. It reads a QR code's DSK itself (`extractDskFromQRCode`: a code matching `^900[01]\d{48,}$`, digits 12-51 as eight 5-digit blocks joined with `-`). After a QR add it shows "locating" until an entry with that DSK appears, and polls the list every 2 seconds until the entry's status reads included or failed. List → `hub_get_radio_details(includeSmartStart=true)`; delete, add and edit → `hub_call_zwave`, which reads the list back after each write and matches a QR add by its DSK |
| `GET  /hub/zwave/deviceFirmware/{devices,files}` | Firmware-eligible Z-Wave devices + available files (`{success, devices:[{nodeId,label}], available}`). Read-only. Feed `hub_get_radio_details(includeFirmware=true)` |
| `GET  /hub/zwave/enable/<bool>` · `/hub/zwave2/{enable,disable}` · `/hub/zwave2/updateStatus` · `/hub/zwaveDetails/update?region=&longRangeChannel=` | Z-Wave radio enable/disable and the stack switch (`zwave2/enable` answers `{success, message}` and, when Z-Wave JS is missing, starts its download; `zwave2/updateStatus` answers `{updateInProgress, zwaveJSReady, zwaveJSVersion, interviewStatus:{totalNodes, completedNodes, pendingNodes, nodes}}`). Feed `hub_set_zwave`. The region and long-range channel update (an `EU` hub sent `UK` read `US` afterwards) is not exposed: both are set on the hub's Z-Wave page and read in `hub_get_radio_details(radio='zwave')` |
| `GET  /hub/zigbee/enable/<bool>` · `/hub/zigbee/updateChannelAndPower?channel=&powerLevel=` · `/hub/zigbee/updateSettings?rebuildNetworkOnReboot=&inactiveDevicePingEnabled=` · `/hub/zigbee/updatePingDevice/<id>/<bool>` | Zigbee enable/disable, channel/power, radio settings (rebuild-on-reboot / inactive-device ping; merged over current), and per-device keep-alive ping (all idempotent). The ping `<id>` is the numeric Hubitat device ID: the Vue table uses the same row ID in `/device/edit/<id>`, separately from the displayed Zigbee short address. MCP gates this targeted write by device selection unless bypass is enabled. Feed `hub_set_zigbee` |
| Z-Wave node/mesh lifecycle (non-idempotent) → `hub_call_zwave`: `GET /hub/zwaveRepair2?resetStats=false` · `/hub/zwaveCancelRepair` · `/hub/zwaveNodeRepair2?` (repair); `GET /hub/startZwaveJoin` · `/hub/stopJoin` + `POST /hub/zwave/securityKeys` `{accept, S2AccessControl, S2Authenticated, S2Unauthenticated, S0Unauthenticated}` (no key is granted without `accept: true`) · `/hub/zwave/securityCode` (inclusion + S2 grant/DSK); `GET /hub/zwaveExclude?ensureStarted=true` → `{"excluding":true\|false}` (`false` while an inclusion runs) · `/hub/stopZWaveExclude` (exclusion ⚠️); `POST /hub/zwave/{refreshNodeStatus,discoverDevice,nodeReinitialize}` (`zwaveNodeId`) · `GET /hub/zwaveNodeDetailGet` (maintenance); `POST /hub2/zwave/nodeReplace` (`{zwaveNodeId}`) + `GET /hub/zwave/nodeReplace/status` + `POST /hub/zwave/nodeReplace/stop`; `POST /hub/zwave/nodeRemove` (`zwaveNodeId`) ⚠️; `GET /hub/zwave2/{startAntennaTest?node=,antennaTestContinue}` | The full Z-Wave lifecycle surface. `zwaveRepair2` starts a repair on both stacks. The hub accepts `discoverDevice`, `nodeReinitialize` and `zwaveNodeDetailGet` on Z-Wave JS but changes nothing there, and accepts node writes for a node number it does not list, so `hub_call_zwave` checks both first. `nodeRemove` removes only a failed node: the page reloads the node list right after it, and `hub_call_zwave(node_remove)` counts it done only when the node has left that list |
| `GET  /hub/rebootZigbeeRadio` · `/hub/rebuildZigbeeNetwork` | Zigbee radio reboot, network rebuild (non-idempotent). The page offers them only while `showReboot` / `showRebuild` are true and ignores the answer. The rebuild answers the plain text `done` when it starts and `cannot rebuild network` otherwise, both with HTTP 200; the reboot answers `done`. Feed `hub_call_zigbee`, which counts only `done` as success for both |
| `GET  /hub/searchZigbeeDevices/<mode>` · `GET /hub/getZigbeeJoinModeStatus` · `GET /hub/stopJoin` | Zigbee pairing (`vue-hub2-add-device.min.js`). One GET starts pairing in `<mode>` (`REGULAR` default; `STRICT_Z3` and `KEYS_IN_CLEAR` each behind a confirm dialog; `IRIS_V1` when the iris option is set) and answers `{deviceMap, initMap, reconfiguredDevices}`; the page repeats it every second for up to 90 seconds (first answer up to 30 s while the network is prepared). `GET /hub/getZigbeeJoinModeStatus` reads the join state without starting anything: `{"rebooting":false,"deviceMap":{},"initMap":{},"reconfiguredDevices":{},"joining":false,"elapsed":0}`. `/hub/stopJoin` (shared with Z-Wave inclusion) ends it and answers `{status:"success"}`, the only answer the page counts as stopped. Feed `hub_call_zigbee`: `pairing_start` sends the search, then reads the join state and counts only `joining: true`; `pairing_status` is the join-state read alone; `pairing_stop` the stop |
| `GET  /hub/zwave/rebootRadio` | Z-Wave radio reboot (`vue-hub2-zwave-info.min.js` `rebootRadio()`, confirm "Reboot Z-Wave radio now?"). The button shows only while `/hub/zwaveDetails/json` has `supportsRadioReboot: true`. Answers `{success, message}`; the page shows `message` (e.g. "Radio reboot is unsupported.") when `success` is not true. Feeds `hub_call_zwave(radio_reboot)` |
| `GET  /hub/clearZigbeeTrustCenterKeys` | Clears the Zigbee radio's trust center keys. The hub's own web UI does not call it; answers with the plain text `done`, with the radio on or off (2.5.3.149, C-7). Feeds `hub_call_zigbee(action='clear_trust_center_keys')` (`confirm`-gated; success only on `done`, the reply returned as-is under `response`) |
| `GET  /hub/zigbeeChannelScan` | The channel-scan UI page only (HTML); it starts no scan. The Vue page fetches `/hub/zigbeeChannelScanJson`, which runs it. No tool uses this page |
| `GET  /hub/matter/enable/<bool>` · `/hub/matter/pair?setupCode=` · `/hub/matter/openPairingWindow?node=` | Matter enable/disable (on a C-7 enable installed and started Matter with no reboot; `rebootRequired` in the Matter details says when one is needed), commission a device by setup code (no current page calls `pair`, and `hub_call_matter` does not use it: see `pairWithNetworkCredentials` below), open a share/pairing window (→ `{success,setupCode}`). `enable` and `openPairingWindow` feed `hub_call_matter` |
| `GET  /hub/matter/reinstall` · `/hub/matter/unpair?deviceId=<id>` | Reinstall the hub's Matter software: `{"success":true}`, after which `matterDetails` reads `installInProgress:true` for about 10 to 20 seconds; `{"success":false}` when it could not start. Unpair one Matter device: the `deviceId` parameter takes the device's Matter `nodeId` (`matterDetails.devices[].nodeId`), not its Hubitat device id. HTTP 200 with an empty body whatever the value, so the tool maps the Hubitat id to the node through `matterDetails.devices` first and reads the list back after; the Hubitat device stays behind. Feed `hub_call_matter(action='reinstall'\|'unpair')` (both `confirm`-gated) |
| `GET  /hub/matter/getCommissionableNodes` | Starts a commissionable-device discovery and answers the plain text `done` after 7 to 12 seconds; the results go only to the Matter log (`getDiscoveredDevice(idx=N) … not found` with nothing nearby). HTTP 500 while Matter is off. Not called by the hub's Matter page; no tool calls it (the log is readable with `hub_get_radio_details(radio='matter', includeLogs=true)`) |
| `GET  /hub/zwavetxpower` · `GET /hub/zwaveRssiGet` | Z-Wave transmit power: on a C-7 (2.5.3.149, both stacks) the read only redirects (302) to `/hub/zwaveInfo` and returns no value. `zwaveRssiGet` asks the legacy radio for a fresh background reading and answers `Done` (500 on Z-Wave JS); the reading itself is `/hub/zwaveRssi`. Not called by the hub's pages; no tool calls them |
| `GET  /hub/zigbee/getSettings` · `GET /hub/zigbee/getQuietDeviceThreshold` | Zigbee stack tables as plain text (Low Ram Concentrator, Source Route Table Size, Route Table Size, Free Message Buffers); the quiet-device threshold answers `not supported` on a C-7. Not called by the hub's pages; no tool reads or sets them |
| **DESTRUCTIVE (radio)** → `hub_call_destructive_ops` (target=zwave\|zigbee\|matter\|thread; the Thread reset row is above, `hub_manage_destructive_ops`, `confirm`-gated) | Radio operations that wipe state or can brick hardware, isolated in one confirm-gated destructive tool. How each hub page sends these and reads the answer (`vue-hub2-zwave-info.min.js`, `vue-hub2-zigbee-info.min.js`, `vue-hub2-matter-info.min.js` and `vue-hub2-thread-info.min.js`, 2.5.3.161); the tool reads each answer at least as strictly as the page: **Resets** — `GET /hub/zwave/resetJson` and `GET /hub/matter/reset` through `fetchJsonAndCallback` (a non-2xx or non-JSON answer is the page's error; the JSON's content is ignored, while the tool also refuses a JSON object that carries `success:false` or `error`, and counts a bare `true` as done (the Z-Wave answer below)), `GET /hub/zigbee/reset` with a bare `fetch` (answer ignored). Captured on 2.5.3.161: the Z-Wave reset answers a bare `true` or `false` (`true` on a C-7 with the radio on, `false` on a hub with no Z-Wave radio, HTTP 500 on a C-7 with the radio turned off), and the Zigbee and Matter resets `{"success":true}`, on a C-7 with both off too. The tool counts only `true` or `{"success":true}` as done; `false`, `{success:false}` or `error` is a refusal and any other answer leaves the outcome unknown. **Device OTA** (`postJsonAndCallback`, every answer read as `{success, message}`; `message` is the page's error text): `POST /hub/zwave/deviceFirmware/start` `{nodeId, target, fileName}` → `{success, progress}`; `/startAvailable` `{nodeId, updateId}`; `/startBatch` `{sourceNodeId, target, fileName, nodeIds, inactivityTimeoutSeconds}` and `/startAvailableBatch` `{sourceNodeId, updateId, nodeIds, inactivityTimeoutSeconds}` → `{success, batch}`; `/abort` `{nodeId}` → `{success, progress:{status}}`; `/abortBatch` `{}` → `{success, batch:{status}}`. Node ids are numbers (the device list's `nodeId`); `target` is the firmware target the details list offers (the tool's `targetIndex`, default 0); the page's batch timeout defaults to 10 minutes (600 s). **Z-Wave chip** — `GET /hub/zwave/startUpdateHubFirmware` (answer ignored), then the page polls `GET /hub/zwave/updateHubFirmwareStatus` `{stage, status, message}` every second (idle answers `{"stage":"IDLE","status":""}` with no `message`, 2.5.3.152): a `status` containing `ERROR` is a failure, stage `REBOOT` makes the page reboot the hub (`POST /hub/reboot`) to run the flash, stage `IDLE` is finished. The tool reads the status once and returns it as `firmwareStatus`; `hub_get_radio_details(includeStatus=true)` returns it as `status.zwaveChipFirmware`. **Zigbee** — the Update firmware button shows only while `/hub/zigbeeDetails/json` has `enabled` and `firmwareUpdateAvailable` true; it runs `GET /hub/zigbee/enable/false`, `GET /hub/zigbee/updateFirmware/latest`, `GET /hub/zigbee/enable/true` one second apart, each read as `{success, message}`, and stops at the first failure (leaving Zigbee stopped). **Restore** — `POST /hub/zwave/localBackup/restore/<importId>` `{confirmation:"RESTORE"}` → `{success, jobId, message}` (`vue-hub2-zwave-local-backup.min.js`) Live on 2.5.3.158 (legacy stack, no update running): `deviceFirmware/abort` `{nodeId}` answers `{"success":false,"message":"Failed to abort firmware update: ..."}` and `abortBatch` answers `{"success":false,"message":"Failed to abort batch firmware update: Batch firmware updates require Z-Wave JS"}`. On 2.5.3.161 the Zigbee firmware update answers `{"success":false,"message":"Not supported"}` on a C-7 (`"Zigbee firmware updates are supported on C-8 Pro hubs only"` on a hub without a Zigbee radio). |
| **DESTRUCTIVE (network/cloud)** → `hub_call_destructive_ops` (`hub_manage_destructive_ops`, `confirm`-gated): `GET /hub/advanced/disconnectWiFi` · `/hub/advanced/disconnectEthernet` (target=network); `GET /hub/advanced/disableCloudController` · `/hub/advanced/enableCloudController` (target=cloud). The disconnects are in `vue-hub2-network-settings.min.js`, the cloud pair in `vue-hub2-settings.min.js` (2.5.3.161). | Network page (`/hub2/networkConfiguration` keys `hasWiFi`, `wlanAddr`, `hasEthernet`, `lanAddr`): Disconnect Wi-Fi shows only while `hasWiFi` and `wlanAddr` are set; its answer is read as text, empty meaning done and any text being the error shown (the page treats a 15 s timeout as disconnected; the tool reports a timeout's outcome as unknown). Shut Ethernet down shows only while both links are up; its answer is ignored and the page moves to the Wi-Fi address (the tool still refuses an explicit `{success:false}` or `error` answer). Settings → Disable Hubitat cloud sends the GET and ignores the answer; the toggle reads `disableCloudController` from `/hub2/hubData`. The tool refuses a disconnect the page would not offer, reads the Wi-Fi answer as the page does, and reads `disableCloudController` back after a cloud change (returned as `cloudDisabled`). Captured on 2.5.3.152: the cloud GETs answer plain text `enabled` / `disabled` (HTTP 200), and `/hub2/hubData` `disableCloudController` (a boolean) reads the new value at once. The disconnect replies are not captured |
| `GET  /hub/cloud/{checkForUpdate,updatePlatform,checkUpdateStatus}` | Hub **platform/firmware** update — token-free cloud path. `checkForUpdate` → `{version, upgrade, status:"UPDATE_AVAILABLE"\|..., releaseNotesUrl, beta, accountEmails[...]}` (live-verified more current than `/hub2/hubData.alerts.platformUpdateAvailable`; `accountEmails` is the hub owner's own account email, which both tools drop from their results). With no update pending `checkForUpdate` → only `{status:"NO_UPDATE_AVAILABLE"}` (no `version`/`upgrade`). `updatePlatform` applies (downloads, installs, self-reboots); with nothing pending it answers `{"success":"true"}` and does nothing (live-verified on 2.5.3.149: still answering, same version). `checkUpdateStatus` → `{status:"IDLE"\|"RUNNING_LATEST"\|...}`. Feeds `hub_update_firmware` (confirm-gated) and `hub_get_info(includeUpdateStatus)`; params and status values: see the 2.5.3 table below. The `/management/firmwareUpdate?token=` family also exists (503 without `/hub/advanced/getManagementToken`) but is not used. |
| `GET  /hub/details/json` | Read the hub's location/identity settings: `{hubName, timeZone, latitude, longitude, zipCode, tempScale, dateFormat, timeFormat, ttsCurrent, mdnsName, platformVersion, hardwareVersion, sunrise, sunset, ...}` (live-verified fw 2.5.0.159; on 2.5.3.149 also `timeZones` and `ttsVoices`, each `[{id, label}]`, and `users`, `macAddress`, `hubUID`, which the MCP server never passes on). Read-only. The read-merge source for `hub_set_system_settings`. |
| `POST /location/update` | The Settings → Location **save** (the live path). Wholesale JSON body `{name, timeZone, latitude, longitude, clock, dateFormat, zipCode, temperatureScale, voice, mdnsName}` — `name` is the hub name, `clock`=`timeFormat`, `voice`=`ttsCurrent`. Because it is wholesale, **omitted fields are blanked**, so a caller MUST read-merge from `/hub/details/json` and override only the changed fields. A timeZone change is saved without a reboot (probed live, 2.5.3.149: uptime kept counting); the page then opens its own "Reboot hub now?" dialog, which posts `/hub/reboot`. The hub does not check the values: an unknown `timeZone` is saved as `GMT` and an unknown `voice` is ignored, both answered `{success:true}` (probed live, 2.5.3.149). Returns `{success, ...}`. Backs `hub_set_system_settings` (one atomic POST; timeZone leg is confirm-gated). NOTE: `GET /hub/updateLatLongTimezone?...` and `GET /hub/updateName?name=` are the **onboarding-wizard** endpoints (they 404 on a configured hub; no script the hub serves on 2.5.3.161 references `/hub/updateLatLongTimezone`) — do NOT use them for a live settings change. |
| `GET  /hub/applyDarkMode/<true\|false>` | HTTP 200 **empty body**; sets the admin-UI dark/light theme. Setter-only — there is **no read-back** (`/hub/details/json` has no dark/theme key), the same shape as `GET /device/setShowOnHome`. Live-verified on fw 2.5.0.159. MAY be firmware-gated (404 on older firmware, like `/device/setShowOnHome` on 2.5.0.157). Backs `hub_set_system_settings(darkMode)` (an independent leg — NOT part of the `/location/update` POST). |
| `GET  /hub/advanced/switchToStaticIp?address=&netmask=&gateway=&nameserver=` | Settings → Network **static IP** save. Query param names RE'd from `vue-hub2-network-settings.min.js` (`switchToStatic()` builds `URLSearchParams({address, netmask, gateway, nameserver})`). Like `switchToDhcp` and `setWiFiNetworkInfo`, it answers with an empty body on success; the page shows any text as the error, e.g. `Hub not compatible` with HTTP 200 where the hub does not support it (probed live, 2.5.3.149). ⚠️ A network change can **disconnect the hub**. Backs `hub_set_system_settings(network:{ipMode:"static", address, netmask, gateway, nameserver})` (an independent, confirm-gated leg — NOT part of `/location/update`). Without `nameserver` it answers `Missing name server`. The new mode shows in `/hub2/networkConfiguration` at once but takes effect at the next reboot. |
| `GET  /hub/advanced/switchToDhcp?nameserver=&useDNSFallover=<true\|false>` | Settings → Network **DHCP** save (also used to override/clear DNS while on DHCP). Param names RE'd from `vue-hub2-network-settings.min.js` (`switchToDHCP()` builds `URLSearchParams({nameserver, useDNSFallover})`). It replaces both DNS values, and the mode takes effect at the next reboot. ⚠️ Can disconnect the hub. Backs `hub_set_system_settings(network:{ipMode:"dhcp", nameserver, useDNSFallover})` (confirm-gated leg). |
| `GET  /hub/advanced/network/ethernetMode/<AUTONEG\|FIXED_100\|FIXED_10>` | Settings → Network **Ethernet speed** (`updateLanAutoneg()` in `vue-hub2-network-settings.min.js`; read back as `lanAutoneg`). Answers `done`. Any other value answers HTTP 200 with `invalid mode, valid modes are: [AUTONEG, FIXED_100, FIXED_10]` and changes nothing (probed live, 2.5.3.161). ⚠️ Can disconnect the hub. Backs `hub_set_system_settings(network:{ethernetAutoneg})` (confirm-gated leg). |
| `POST /hub/advanced/dnsSettings` | Settings → Network **DNS** save, with the IP mode left alone (`saveDNSSettings()`). Form body `dhcpNameservers`, `staticNameservers` (addresses joined by `, `) and `useDNSFallover`; all three are replaced, so send the current values of those that stay. Answers `{success, message}` and refuses a bad address with its own message (probed live, 2.5.3.161). The page needs `staticNameservers` while a static IP is in use, and offers the fallback only with DHCP. Backs `hub_set_system_settings(network:{nameserver, useDNSFallover})` without `ipMode` (confirm-gated leg). |
| `GET  /hub2/networkConfiguration` | Read the Settings → Network state the Vue page loads (`reloadNetworkConfiguration()`/`processNetworkConfiguration()` in `vue-hub2-network-settings.min.js`). Keys: `usingStaticIP` (Boolean; drives `ipMode`), `wlanAddr`, `dnsServers`, `staticIP`/`staticGateway`/`staticSubnetMask`/`staticNameServers` (the SAVED static config, present whether or not static is the active mode — null on a DHCP-only hub; there is **no** current-gateway field), `dhcpNameServers`, `useDNSFallover`, `lanAutoneg`, `hasEthernet`, `hasWiFi`, `wifiNetwork` (joined SSID — **never** the psk/password), `wifiDriversInstalled`, `restartBonjourOnSchedule`, `hubVersion`. Read-only. Backs the `network` block folded into `hub_get_info(includeNetwork=true)` (explicit-allowlist projection; the current LAN address is the top-level `localIP`, not here). |
| `GET  /hub/advanced/setWiFiNetworkInfo?ssid=&psk=` | Settings → Network **join WiFi** (Ethernet-only hubs). Param names RE'd from `vue-hub2-network-settings.min.js` (`joinWiFiNetwork()` builds `URLSearchParams({ssid, psk})`; an async variant `setWiFiNetworkInfoAsync` + `getWiFiNetworkInfoAsyncStatus` exists for WiFi-capable hubs but is not used). ⚠️ Can disconnect the hub. Backs `hub_set_system_settings(network:{wifiSsid, wifiPassword})` — `wifiPassword` maps to `psk` (confirm-gated leg). |
| `GET  /hub2/hubMeshJson` | (The Hub Mesh admin PAGE itself is `/device/hubMesh` — Settings → Hub Mesh; the mesh endpoints below are what that Vue page calls.) **Hub Mesh** (hub-to-hub device/variable sharing between Hubitat hubs on the same LAN — NOT the Z-Wave/Zigbee radio mesh) — the whole page payload in one read. Keys (from the Vue `populatePage`): `hubList` (peer hubs; live rows on current firmware: `{active, bootId, deviceIds[], hubId (UUID string), hubVarNames[], ipAddress, lastActive (ms), name, offline, syncGeneration, uiSSLOnly, uiSecurityEnabled, warning}`), `hubMeshToken` (THIS hub's own mesh auth token — a credential; the text `No token defined yet` until one is generated), `hubMeshEnabled` (bool), `fullRefreshInterval` (seconds, `0`=Never), `sharedDevices` (this hub's devices shared INTO the mesh: `id`, `name`, `childCount`), `privateDevices` (this hub's UNshared devices — can be hundreds), `localLinkedDevices` (remote devices linked ONTO this hub: `id`, `name`, `childCount`, `appsUsing[]`, `sourceHubId`), `availableLinkedDevices` (remote shared devices: `childCount`, `childDevice`, `deviceDisplayName`, `deviceId`, `hubId`, `hubIpAddress`, `hubName`, `linkedLocally`), the four hub-variable analogues `localHubVariables` / `sharedHubVariables` / `localLinkedHubVariables` / `availableLinkedHubVariables` (variable rows carry `name` and `type`; available ones add `hubName`, `hubId`, `linkedLocally`; linked ones add `sourceVarName`, `sourceHubId`, and their `name` is "<name> on <peer>"), `modeHubId` (the peer hub whose modes this hub follows; **empty, null or absent means local modes** — `""` after `/device/followModes/none` — and the UI maps it to `"none"`), `modeHubName` (that peer's name), and `migrationSourceHubs` / `migrationDestinationHubs` (`{id, name}` options for the migrate action below). Read-only. Backs `hub_get_hub_mesh`, which passes every key through except `hubMeshToken` (only with `includeToken`) and `privateDevices`/`localHubVariables` (COUNTS only). |
| `GET  /hub/advanced/enableHubMesh` · `/hub/advanced/disableHubMesh` | Turn Hub Mesh on/off. ⚠️ **Both require a hub REBOOT to take effect** — the UI's own message is "Hub mesh enabled/disabled, please reboot the hub." Back `hub_update_hub_mesh(enabled)`. |
| `GET  /device/setHubMeshFullRefreshInterval/<seconds>` | Hub Mesh full-sync interval; `<seconds>` rides in the path and `0` is Never. The hub's own picker offers `0`, `120`, `300` and `3600`, but the endpoint also takes others, such as `600`, and moves `42` to `60` and `86400` to `3600`: read `hubMeshJson.fullRefreshInterval` back. Backs `hub_update_hub_mesh(fullRefreshInterval)`. |
| `GET  /hub/advanced/enableHubMeshAlwaysFetchOnFullRefresh` · `/hub/advanced/disableHubMeshAlwaysFetchOnFullRefresh` · `/hub/advanced/isHubMeshAlwaysFetchOnFullRefreshEnabled` | Hub Mesh "always fetch on full refresh" switch. On no hub page and undocumented. The switch answers the text `enabled` / `disabled`, the read `true` / `false`. Backs `hub_update_hub_mesh(alwaysFetchOnFullRefresh)` and that key of `hub_get_hub_mesh`. |
| `GET  /hub/advanced/getInitialHubMeshPeers` · `/hub/advanced/setInitialHubMeshPeers?<ip>` | Peer hubs to contact by IP address, for one the hub does not find by itself. On no hub page. The set answers `done`; `?none` clears the list. No tool uses them. |
| `GET  /device/followModes/<hubId>` | Make this hub follow a peer hub's location modes; `<hubId>` is a peer's `hubId` from `hubMeshJson.hubList`, or the literal `none` to revert to this hub's own local modes. An id the hub does not know is stored anyway and answered 200, so check it against `hubList` first. Backs `hub_update_hub_mesh(modeHubId)`. |
| `POST /device/setHubMeshToken` (JSON) | Store a PEER hub's mesh auth token on this hub — needed when that peer has UI login security. Body `{"hubId": <peer hubId>, "token": "<peer's hubMeshToken>"}`; the Vue page (`saveHubMeshToken()`) sends `hubId` exactly as `hubMeshJson.hubList` gave it (a UUID string on current firmware). Answers `{}` even for a hubId it does not know. Backs `hub_update_hub_mesh(peerHubId, peerToken)`. |
| `GET  /device/generateHubMeshToken` · `/device/hubMeshReconnect` · `/device/hubMeshFullRefreshNow` | Hub Mesh maintenance verbs: regenerate THIS hub's mesh token (invalidates the token peers already stored), reset + reconnect the mesh links (temporarily drops current connections), and trigger a full sync now. The page ignores the responses. The hub answers ok to reconnect and full sync while Hub Mesh is off too, so the tool checks `hubMeshEnabled` first. Back `hub_update_hub_mesh(regenerateToken + confirm)`, `(reconnect)` and `(refreshNow)`. |
| `GET  /device/migrateAllLinkedDevices?sourceHub=<id>&targetHub=<id>` | Repoint every device linked from one hub to another; the page says to use it only after restoring a backup from one hub to the other; ids are `migrationSourceHubs[].id` / `migrationDestinationHubs[].id`. Answers TEXT: empty = "Migration complete.", non-empty = the hub's own error message (`Invalid hub id` when an id is not a UUID). A well-formed id it does not know still gets the empty answer. Backs `hub_update_hub_mesh(migrateLinkedDevices + confirm)`. |
| `GET  /device/addToMesh/<deviceId>` · `/device/removeFromMesh/<deviceId>` · `/device/createLinked/<hubId>/<deviceId>` | Per-DEVICE Hub Mesh sharing: share/unshare one of this hub's devices, and create a local linked device from a peer's shared device (`hubId`+`deviceId` from `availableLinkedDevices`); a linked device is removed with `forceDelete` (next row). No dedicated MCP tools: linking is `hub_create_device(meshSourceHubId, meshSourceDeviceId)`, unlinking `hub_delete_device`, and per-device mesh flags are set through `hub_update_device` (`meshEnabled`/`meshFullSync` on the wholesale `POST /device/update` form). |
| `GET  /device/forceDelete/<deviceId>/json` | The Remove dialog's plain delete for any device, a Hub Mesh linked device included: `{status: success\|partial\|failed}`. It answers `success` for an id that does not exist, so read `/device/fullJson/<id>` first (a missing device there is a 404 `{userMessage}`) and again afterwards. A device whose `fullJson` returns `parentApp` is deleted through `/installedapp/deleteDevice/<appId>/<deviceId>` (`{"error":false}`) instead; `device.parentAppId` stays after the app is gone, and that route then answers `app N not found` while this one works. Backs `hub_delete_device`. |
| `GET  /hub2/addVarToMesh/<name>` · `/hub2/removeVarFromMesh/<name>` · `/hub2/createLinkedHubVar/<hubId>/<name>` · `/hub2/updateLinkedHubVar/<localName>/<hubId>/<name>` | Per-VARIABLE Hub Mesh sharing: share/unshare a local hub variable, create a local linked variable from a peer's shared one, and point an existing linked variable at another shared one (the page's "Link to another hub variable"). The hub renames the relinked variable to `<name> on <peer hub name>` (exact, case-sensitive) and first deletes whatever variable has that name; relinking to a source of the same name on a peer hub of the same name deletes the variable itself, with a 200 and an empty body. Rule Machine rules follow the new name in their settings, but a running rule keeps its subscription to `variable:<old name>` until its Done runs. Each peer's `hubVarNames[]` in `hubMeshJson` drops a deleted or unshared source within seconds; the hub still accepts a write to the linked copy, which reaches an unshared source and not a deleted one (2.5.3.152). The Vue page applies `encodeURIComponent` to the variable name only; `hubId` goes in raw. Backs `hub_set_variable(meshShared)`, `hub_set_variable(meshSourceHubId, meshSourceName)` and the `hub_create_variable` Hub Mesh link. The platform client re-encodes a request's `path` (`%` included) and leaves `/` as a separator, but sends `uri` as given, so these calls encode each segment and send it on `uri` (`hubInternalGetEncoded`, `_hubRequest` option `encodedPath`): a raw `/` splits the segment, and `_hubRequest` refuses a raw `?`. |
| `GET  /hub2/localBackups` · `/hub2/cloudBackups?reload=` | Whole-hub DB backup lists — local = array of `{name,createTime,createTimeOrig,fileSize}`; cloud = `{backups:[{path,createTime,createTimeOrig,fileSize,hubVersion,hubName,hubUID,thisHub,hasZigbee,hasZWave,hasFiles,account,…}]}` (`account` is the owner's email address) for every hub on the account (`thisHub:true` marks this hub's; its `hubUID` is `/hub2/hubData` `hubId`). A cloud answer with a `message` is a failed read, not an empty list. `fileSize` is rounded down (21623265 bytes is listed as `20 MB`). `reload=true` is the page's Reload button; an ordinary load sends `false`. Read-only. Feed `hub_list_backups(scope=hub_local\|hub_cloud)` (issue #259 item #1). The cloud list lags: a deleted backup stayed listed for over four minutes on a C-7 (`reload=false`). Distinct from the source-code item backups (`hub_list_backups` default scope=source). |
| `GET  /hub2/restoreLocalBackup?fileName=` · `/hub2/restoreCloudBackup?fileName=<path>&restorePassword=<pwd>&restoreToken=<token>&suppressZWaveFirmwareMismatchHubNewer=&restoreZb=&restoreZw=&restoreFiles=&deleteExistingFiles=&t=<ms>` · `/hub2/restoreUploadedBackup` | Whole-hub DB restore — local by fileName; cloud by the backup's `path` (sent as `fileName`) + `restorePassword` + per-subsystem restore flags (DB always; Zigbee/Z-Wave/files opt-in); or a previously-uploaded backup. **ALL reboot the hub** → `{success}`; a failed cloud or full restore also answers `message` and a flag per part (`database`, `zigbee`, `zwave`, `fileManager`), which the page shows as done or failed. Do not trust the flags: they are left over from the previous restore (also after the reboot), so a refused restore can answer all four true. `success:false` does not mean nothing changed: asked for radios the backup lacks, the hub answers `The hub database was restored and the hub will reboot. Missing Zigbee backup property: zb.channel`. A wrong password answers `Failed to decrypt backup, password may be incorrect.` The page labels a backup whose `hubUID` is not this hub's "Migrate" instead of "Restore". Feed `hub_restore_backup(scope=hub_local\|hub_cloud\|hub_uploaded)`. (`GET /hub/restoreWithReboot?localOnly=&onboarding=` is the ONBOARDING-only variant — 404s on a configured hub; not used.) |
| `GET  /hub2/deleteLocalBackup?fileName=` · `/hub2/deleteCloudBackup?path=` | Delete a whole-hub DB backup (local by name, cloud by path) → `{success}`. A missing name gets a bare `{success:false}`. Feed `hub_delete_backup(scope=hub_local\|hub_cloud)`. |
| `POST /hub2/prepareCloudRestore?fileName=<path>` · `POST /hub2/discardPreparedCloudRestore?restoreToken=` | The page prepares every cloud restore first → `{success, message, restoreToken, zWaveDetails, passwordProtected, fileManagerDetails:{hasFiles, fileManagerStatus, fileManagerDegraded, fileManagerExcludedCount}}`; `fileManagerDegraded` with a count means the hub left that many File Manager files out (100 MiB limit), and the page asks the user to accept that before restoring; an unknown path answers `success:false`, `Could not determine the size of the selected cloud backup.` Without cloud restore rights: `This hub does not have cloud restore entitlements.` The hub downloads the whole backup before it answers. The token goes on `restoreCloudBackup`, with `restorePassword` empty unless `passwordProtected`; the discard call drops a token that will not be used. The prepared file belongs to the session that asked (`Set-Cookie: HUBSESSION`): send that cookie on both calls. Without it the restore downloads the backup again, and the discard answers `success:true` but leaves the file on the hub's disk. `zWaveDetails` is `{hasZWave, zWaveBackupFormat, sameHub, activeZWaveFormat}` (`zwave-js-v1`, `zipgateway-v1`, `serialapi-v1`). The page leaves Z-Wave out when the formats differ or are unknown, when the backup is another hub's and the two are not both `zwave-js-v1`, and for `serialapi-v1` in a full local backup; the hub then leaves it out too and still answers `success:true`. Zigbee is offered from the list entry's `hasZigbee`. Back `hub_restore_backup(scope=hub_cloud)`. |
| `GET  /hub/cloud/triggerBackupWithStatus?migration=false` | "Back up to the cloud now" (`vue-hub2-backup-restore.min.js`; `migration=true` is the migration backup). Answers when the upload ends: `{status, degraded, message, database, zigbee, zwave, fileManager, upload}`; without a cloud subscription `status:false` with a message. A failed request answers only a generic sentence; the reason can be in `/hub2/backup/json` `lastCloudBackupMessage`. Backs `hub_create_backup(cloud=true)`. |
| `POST /hub2/uploadBackup` (multipart `uploadFile`=.lzf) | Upload an external `.lzf` to stage it for `restoreUploadedBackup`. Browser multipart; the MCP path (`hub_restore_backup scope=hub_uploaded`) fetches the `.lzf` from `backupUrl` and hand-rolls the multipart POST itself (OPEN-WORLD). Use case: migrate a backup from another hub / restore an off-hub archive. |
| `GET  /hub2/backup/json` | Read the automatic-backup schedule + cloud entitlements — `{databaseCleanupTimeHour,databaseCleanupJobMinute,localBackupFrequency,cloudBackupFrequency,backupPassword,hasCloudBackupEntitlements,hasCloudRestoreEntitlements,hasC8MigrationEntitlements,hasC8ProMigrationEntitlements}`. Note the field-name skew vs the write endpoint (read `databaseCleanupTimeHour`/`databaseCleanupJobMinute` ↔ write `hour`/`minute`); `backupPassword` is a SECRET: the Vue page fills its password field from it and posts it back as `cloudBackupPassword` on every save. Live-verified on 2.5.3.149: it reads back as set, null when none is set, and the hub accepts a schedule with cloud backup on and no password. Read-only. Backs the automatic-backup `schedule` block folded into `hub_list_backups` (hub scopes) and the read-merge inside `hub_create_backup`'s `schedule` write. |
| `POST /hub2/updateBackupSchedule` | Set the automatic-backup schedule — body `{localBackupFrequency,cloudBackupFrequency,hour,minute,cloudBackupPassword}` → `{success}`. The hub does not validate the values: on 2.5.3.158 it answers success to an out-of-range hour, minute or frequency and stores a different value (1 for a frequency of 4, 6 or 30, on 2.5.3.161), so the tool checks them. Folded into `hub_create_backup` (`schedule`/`scheduleOnly`). |
| `GET  /hub/backupDB?fileName=latest` · `/hub/backup/statusJson` | The LAN page's create-and-download form (the `.lzf` is streamed back; GET) + progress poll (`{backupInProgress,cloudBackupInProgress}`). Idle is not proof of a backup: it reads the same before one starts and after one fails. Only a new entry in `/hub2/localBackups` is, and that entry is listed before the file is finished, while `backupInProgress` is still true. `hub_create_backup` uses `createLocalBackup` instead, which answers when the backup is written. |
| `GET  /modes/list/json` | Location modes list — feeds the VRB mode trigger/condition/action dialogs |
| `GET  /modes/json` | Full modes payload: `{modes:[{id,name,icon,conditions}], currentModeId, selectedModeManager (builtIn\|legacy\|app\|none), modeManagerAppId, legacyModeManagerAppId, easyModeManagerAppId}` (live-probed fw 2.5.0.157; `none`, `legacyModeManagerAppId` and app id `0` for an app that is not installed seen on fw 2.5.3.149; `selectedModeManager` echoes the selected option id — observed `app` on the e2e hub). Read-only. Feeds `hub_list_modes`, the `hub_manage_mode` activate read-back and saved icon for a rename, and the `hub_set_mode_manager` checks |
| `POST /modes/jsonCreate` · `POST /modes/jsonUpdate` · `GET /modes/jsonDelete/{id}` | Mode CRUD (Vue Modes UI). Create/update POST the mode object `{name, icon?}` (+ `id` for update); delete is id-in-path. The Modes page sends `{id, name, icon, daysOfWeek}`; an update without `icon` sets the saved icon to null (live-probed fw 2.5.3.161). Returns `{success, message?}`, with HTTP 200 for a refusal too (`Mode not found`). The hub accepts an empty name, a name already in use, and deleting the mode it is in, after which it reports its first mode as the current one, with no mode event. Back `hub_manage_mode` (create/rename/delete) |
| `POST /location/mode/update` | Activates a mode: JSON body `{"modeId": <id>}` (the Modes page's `activateMode`, which ignores the reply and re-reads `/modes/json`). Backs `hub_manage_mode` activate, which confirms through `/modes/json` `currentModeId`. Returns `{"status":"success"}`. The hub activates by the mode's name: with two modes of one name, either id activates the first (live-probed fw 2.5.3.152), so `hub_manage_mode` refuses to activate a mode, by id or by name, while another mode has the same name. It tells names that differ only by case apart (live-probed fw 2.5.3.161). An unknown id is an HTTP 500 |
| `GET  /modes/setModeManager/{builtIn\|legacy\|app\|none}` · `GET\|POST /modes/easyModeManager/json` | Mode Manager: select which manager runs (valid ids from the Vue `modeManagerOptions` — `builtIn` and `none` ("Other apps", no manager runs) always, `legacy` when a legacy app exists, `app` only when `modeManagerAppId` is set; **`easy` is rejected "Invalid mode manager"**, live-confirmed on the e2e hub). The hub also answers `success:true` for `app`/`legacy` with no such app installed, and then `selectedModeManager` is `none` and no manager runs; selecting a manager enables its app and disables the other. Reselecting the current manager changes nothing in its app. Disabling the selected app makes `selectedModeManager` read `none`, and selecting it again enables it (live-probed 2026-12-25). While `builtIn` is selected `/modes/json` also returns `existingDeviceIds` (numbers). `easyModeManager/json` is the built-in/**Integrated** Mode Manager's per-mode conditions (GET reads, POST replaces the whole set, keyed by mode id plus `alt-<modeId>` and `exitAway`; independent of the selected manager; a key for a mode that does not exist is stored too, and deleting a mode keeps its keys; each value is a list of objects, but the POST answers `success:true` for any value, and a mode id key whose value is something else (a string, a number, `["x"]`, a non-empty object) makes `/modes/json` answer 500 until a good block is POSTed, live-probed 2026-12-26; these are stored but never fire: text ids in the list for the device type (`switches`; `deviceIds` is only what the page shows), a list with any device not on the hub, even next to a working one (the save logs `missing device parameter`; after a deletion the condition fires for the others only until the next save), `timeOfDay` as a number, times like `14:30` or `930`, an event not in the Modes page's words (`Turned on` for `Turns on`), an unknown `triggerType`, and a sunrise or sunset condition while the hub has no location, live-probed fw 2.5.3.161; returns `{}` when none set). The Integrated Mode Manager (`easyModeManagerAppId`) has one setter app per key, listed in `childApps` of its `/installedapp/configure/json/<id>`. A setter's `statusJson` has the key in `appState` `modeId` (a number for a mode id) and, for each condition the hub can use, a handler `checkTriggers_<place in the list>` in `eventSubscriptions` or `scheduledJobs` (either is null when empty), there as soon as the POST answers. `daysOfWeek` has none: it only limits the other conditions. Nor has `timeIsBetween` (`triggerCondition` `specificTimes`, `startTime` and `endTime` as `HHmm`), which the Modes page does not offer: it limits the others too, and a time such as `9:30` in it keeps the mode from ever activating. The Modes page offers the trigger types `timeOfDay`, `sunriseSunset`, `presence`, `illuminance`, `switch` and `button`. A POST while another manager is selected stores the conditions but does not reach the setters, and selecting `builtIn` afterwards does not either, so an erased condition still fires then; `hub_set_mode_manager` POSTs the stored block again when it selects `builtIn`. `hub_set_mode_manager` reads the triggers back after the save (live-probed 2026-12-31, fw 2.5.3.161). Back `hub_set_mode_manager` + `hub_list_modes.modeManager` |
| `GET  /appui/createBasicRulesChild` | Server-creates a new Basic Rules child → `{success, appId}`. No script the hub serves on 2.5.3.161 references `/appui/`; the MCP server never used it |
| `GET  /appui/clearEmptyBasicRules` | Sweeps empty (never-saved) Basic Rules children. Not referenced on 2.5.3.161 either |
| `GET  /app/hubitatSafetyMonitor` | Opens the HSM app. Answers 302 with `Location` `http://<hub>/installedapp/configure/<HSM app id>` (still so on 2.5.3.161, though no script the hub serves there references it), or `/installedapp/list?section=apps` when HSM is not installed (firmware 2.5.3). `/hub2/appsList` nests each HSM rule (`data.type` `HSM Rule`) under the HSM app's node. `hub_set_hsm` and `hub_get_hsm_status` use neither: the app API's `getInstalledAppIds("hubitat", "Hubitat® Safety Monitor", null)` finds HSM, and `getChildAppsByParentId` its rules, each with `getState()`; `disabled` is only on what `getAppByAppId` returns, and the rule names are in the `HSMruleList` location variable, which leaves out a rule that was never opened. HSM's `/installedapp/statusJson/<id>` `appState` describes each arm mode's sensors as text in `hasAway`, `hasHome` and `hasNight`; the text is empty when none are chosen, and HSM then ignores that mode's arm command (live-probed fw 2.5.3.161), so `hub_set_hsm` reads it and refuses. Other `appState` values `hub_set_hsm` and `hub_get_hsm_status` read (same firmware): `rulesArmed` (absent until the rules are first armed or disarmed; stays `true` after the last armed rule is deleted, and `disarm` arms the rules only when it is not `true`), `allDisarmed` (cleared by `armAll`, although smoke and water stay off until `disarm`), `alerting`, `delayedAlerts` (alert delay running), `childAlerting` (a rule alerts: `true`, `false` or a list), `alertingRules` (their names), and `which`, `alertDevice`, `alertValue`, which keep the last alert after it ends; `which` is `Arming` when HSM refused to arm. `hasSmoke` and `hasWater` describe those sensors as text, empty when none are chosen. `eventSubscriptions` has a sensor (`water.wet`, `smoke.detected`, `contact.open`) only while HSM monitors it, and always the arm, disarm and cancel buttons and the cancel switch (handlers such as `armAwayHandler`, `disarmButtonHandler` and `cancelSwitchHandler`): after `disarmAll` no smoke or water is left, and `disarm` subscribes them again only while the status is still `allDisarmed` (an arm command that changes it ends that). Smoke, gas and carbon monoxide sensors share the handler `smokeHandler`, water sensors have `waterHandler`, and intrusion sensors `intrusionHandlerAway`, `intrusionHandlerHome` or `intrusionHandlerNight`. `hasCustom` lists the HSM rules as text, written only when HSM's own page renders: while it is empty, `disarm`, `armAll` and `disarmAll` leave every rule as it is, and `armRules` and `disarmRules` still act on them; one listed rule is enough for HSM to act on all. `appState` is empty for a moment while HSM saves it. Each HSM rule's own `statusJson` has `armed` in `appState` (absent until first armed or disarmed) and its name in the `origLabel` app setting; HSM does not arm or disarm a rule whose app is disabled, nor end its alert. A rule's `appState` also has `alerting`, and `lastEvtName` and `lastEvtValue` (the sensor that set it off, kept after the alert ends). HSM's `alertingRules` can miss a rule when several alert at the same moment, and Cancel Alerts on one rule's page can clear `childAlerting` while others still alert: `disarm` and `cancelAlerts` then leave those alerting; `disarmRules` ends them, and so does a location event `cancelRule` with the rule's app id, which leaves the rule armed. HSM logs `hsmRules` (`armedRule` or `disarmedRule`, the rule's name first in the text, or `null` for a rule never opened, and its app id as `appId` in the JSON text of `data`) for each rule it arms or disarms, then `hsmSetArm` `armRules` or `disarmRules` with the text `hsmEvent`; a disabled HSM app logs nothing and ignores every command, but its armed rules still alert. `armAll` arms no rule while `rulesArmed` is `true`; `armRules` does. During an exit delay HSM's `scheduledJobs` has `delayArmAwayH`, `delayArmHomeH` or `delayArmNightH`, whose `nextRunTime` is when it arms; `cancelAlerts` removes it and the status stays `arming...` until `disarm` (live-probed 2026-12-31, fw 2.5.3.161). |
| `GET  /hub2/userAppTypes` · `GET  /hub2/appsList` | App-type catalog sources. `/hub2/userAppTypes` is the Apps Code registry — a JSON **array** of user (community) code DEFINITIONS, each with its class `id` + `usedBy`, including child-app templates with zero running instances; it omits `menu` and all built-in types. `/hub2/appsList` (the payload the Apps admin page loads) is a **Map** with `userAppTypes[]` and `systemAppTypes[]`, each entry carrying `{id, namespace, name, menu, …}` — `menu` = the Apps/Automations/Integrations tab the app's `definition()` declares. `hub_list_apps(scope='types')` reads the registry as its primary source (built-in types never appear there) and layers `menu` + the built-in (`systemAppTypes`) catalog on from `/hub2/appsList`, matching by class id then namespace+name. A missing `appsList.userAppTypes` only nulls community menus (the types still list from the registry); a missing `systemAppTypes` omits the built-ins. Read-only. `hub_delete_bundle(deleteCode:true)` reads the registry (with `/hub2/userDeviceTypes` and `/hub2/userLibraries`) to check the bundle's stored code ids before the delete and to report which were deleted after it; `hub_install_bundle` reads all three before and, on a failed install, after, to report code the install still added. |
| `GET  /hub2/appsList` (`hidden`) | Every instance node's `apps[].data.hidden` is `true` when the app is hidden in the Apps list; child nodes nest under their parent's `children`, which gives each child its parent id. The hub leaves some apps it creates itself (the Easy Mobile Dashboards for every room and for All Devices) hidden there or off the list entirely. `hub_get_device`'s dependents (`relationships.appsUsing`) read it for the `parentAppId` and `notAddedByUser` markers, only when the platform lookup reports apps the device page leaves out |
| `GET  /app/list/single/data/<id>` · `/driver/list/single/data/<id>` · `/library/list/single/data/<id>` | The record each code editor page loads (`fetchAppData`/`fetchDriverData`/`fetchLibraryData` in `vue-hub2-app-code-editor.min.js`, `-driver-code-editor` and `-library-code-editor`): a JSON **array** whose element 0 is the code. Checked live: an app record has `id, version, author, category, description, icon*Url, name, namespace, menu, type, singleInstance, installOnOpen, parentAppId, singleInstanceInstalledId, documentationLink, videoLink, private, source, importUrl, oauthClientId, oauthClientSecret, installedAppCount`; a driver `id, version, name, namespace, author, type, category, parentAppTypeId, private, source, importUrl, installedDriverCount`; a library the `/hub2/userLibraries` row plus `usedByAppTypeCount, usedByDeviceTypeCount`. **`oauthClientId` and `oauthClientSecret` are secrets** (built-in app records carry them too). An unknown id answers `[]`; a built-in (`type: "sys"`) app or driver answers its record with `source: ""`. **Each app or driver read keeps hub memory**, about the size of the source: 2.4 MB of free memory per read of a 2.5 MB app on a C-7, not returned 20 s later, where `ajax/code` kept none. A library read keeps none (a 2 MB library, five runs). So `hub_get_source` reads only libraries here, for the `namespace` that `ajax/code` leaves out, and app and driver version checks read the code lists (`_itemRowVersion`). Library update and backup reads and the app OAuth read still use it. |
| `GET  /app/ajax/code?id=<id>` · `/driver/ajax/code?id=<id>` · `/library/ajax/code?id=<id>` | The source `hub_get_source` reads for apps and drivers: `{id, name, version, source, status}` for an app or library, the same without `name` for a driver. Checked live: an unknown app id answers those keys as `null` with `status: "success"`, an unknown driver id answers HTTP 500, an unknown library id answers HTTP 404, and a built-in app or driver answers `source: ""`. |
| `GET  /hub2/userLibraries` | The Libraries Code page list: a JSON **array** of `{id, version, author, category, description, name, namespace, type, documentationLink, updateTime, usedByAppTypes, usedByDeviceTypes, private, lastModified, source}`. `usedByAppTypes`/`usedByDeviceTypes` are strings (`""` when nothing includes the library) and `source` is `null`. `hub_list_libraries` keeps id (as a string), name, namespace, version, both usedBy strings and `lastModified`. A failed or non-array read is `success:false`. |
| `GET  /hub2/userAppTypes` · `/hub2/userDeviceTypes` (row fields) | The Apps Code and Drivers Code lists: arrays of `{id, name, namespace, lastModified, usedBy: [{id, name}]}`, with `oauth` (`"enabled"`/`"disabled"`) on app rows and `capabilities` on driver rows. `hub_list_apps(scope='types')` and `hub_list_drivers` pass the rows through; a failed or non-array read is `success:false`. |
| `GET  /hub/reliability/checkins` | The Troubleshooting Center (firmware 2.5.3 and later). Each read runs a fresh scan (several seconds) and updates `lastSeenAt` on the open `history` entries, as opening the page does. Top-level keys: `appFindings`, `backgroundMonitoringEnabled`, `backgroundScanIntervalHours`, `findings`, `generalFindings`, `generatedAt`, `history`, `lastBackgroundScanAt`, `monitoredDeviceCount`, `scanDurationMillis`, `settings`, `thresholdHours`. Finding keys: `device:<findingType>:<deviceId>` and `app:<findingType>:<appId>`; general findings use their own `id` (e.g. `radio:zwaveUnhealthy`, `hub:CLOUD_UNAVAILABLE`, `radio:zigbeeNearby:<channel>:<eui>`, `device:lowBattery:<id>`, `device:network:<id>`). `settings.snoozedUntil` is keyed by the same key. `history` entries carry `id` (findingId + `:` + firstSeenAt), `findingId`, `findingType`, `title`, `firstSeenAt`, `lastSeenAt` and `resolvedAt` (epoch ms numbers; `resolvedAt` null while the finding is open). Feeds `hub_get_device_health(includeTroubleshooting=true)` |
| `GET  /hub2/userBundles` | The Bundles page list: a JSON **array** `[{id:<int>, name, namespace, private:<bool>, content:"apps [A, B], drivers [], libraries [L]"}]` (live-probed C-7, 2.5.2.139). `content` is a display summary only: a name containing `]` cannot be split out of it. Not used by the MCP server, which reads `/bundle/list/json` for the stored code ids. Read-only. |
| `GET  /bundle/list/json` | Every bundle record with the code ids the hub stored for it: `id`, `name`, `namespace`, `appTypeIds`, `deviceTypeIds`, `libraryIds`, `sourceUrl` (the URL it was installed from), `contentReadable` (the same display summary as `content` above), plus `sourcePassword` / `encryptedPassword` (the zip password; **never return or log these**). Answers on 2.5.2.135 and 2.5.3.123 (maintainer probe); the exact JSON nesting is not captured yet, so `hub_list_bundles` reads a top-level array or a map holding it under `bundles` (`_bundleListRecords` in `libraries/mcp-bundles-lib.groovy`). `hub_list_bundles` returns the records without the password fields, and `hub_install_bundle` diffs it before and after an install to find the new bundle, `sourceUrl` breaking a tie. Read-only. |
| `GET  /bundle/json/<id>` | One bundle record (same fields) under `bundle`; `{"success":false}` for an id the hub does not have. Answers on 2.5.2.135 and 2.5.3.123. `hub_delete_bundle` reads it as its existence check and for the code ids `deleteCode` backs up, deletes and re-checks, and again after a delete the hub did not confirm; `hub_export_bundle` reads it for the default file name (`_bundleRecordReply` holds the assumed shape). `/bundle/editorData/<id>` exists only on 2.5.3 beta. Read-only. |
| `GET  /bundle2/uploadZipFromUrl?url=&pwd=&private=` | Install a bundle .zip the hub fetches (HPM's path) → `{"success":true,"message":null}`. The reply carries **no bundle id**; a fresh install after a delete gets a new id (3, 4, 5, ...), so `hub_install_bundle` finds the id by reading `/bundle/list/json` before and after. A refused install can still leave part of the zip's code in Code (e.g. its app when the hub refuses a library name). `private` is HPM's installer flag. |
| `GET  /bundle2/processUploadedZip` | The Bundles page's import-from-file path: the browser uploads the zip first, then this call installs it (`vue-hub2-bundles-code.min.js` `doImport`, tab 0). Not used by the MCP server: it installs from a URL instead. |
| `GET  /bundle/deleteJson/<id>` | Delete a bundle (what the Bundles page calls) → `{"success":true,"message":null}`. Returns `success:true` **even for an id that does not exist** (99999), so `hub_delete_bundle` reads `/bundle/json/<id>` first. Without `full` the delivered code stays in Code. Replaces the older `GET /bundle/delete/<id>` (302). |
| `GET  /bundle/deleteJson/<id>?full=true` | The page's "delete bundle code" option: also deletes the code ids stored on the bundle record (`appTypeIds` / `deviceTypeIds` / `libraryIds`), not code matched by name. Code still in use (e.g. app code with an installed instance, a library another app `#include`s) is **kept silently**: the call still answers `success:true` and removes the bundle. When a stored id has no code behind it (e.g. the library was deleted by hand) it answers `{"success":false,"message":null}` **after** deleting the bundle and the rest of its code (maintainer probe, C-7 2.5.2.135). `hub_delete_bundle(deleteCode:true)` refuses such a bundle up front and re-reads the code lists to report `codeDeleted` vs `codeKept`. |
| `GET  /installedapp/configure/json/<id>` | Full live config page (sections, inputs, settings) — the RM **read** path the MCP server uses |
| `POST /installedapp/update/json` | Classic settings POST (`dynamicPage` submit) — the RM **write** path |
| `*    /installedapp/btn` | Classic page-button click. **RM rule-local-variable delete is a two-step `btn` flow** (NOT present in the Vue/`appUI` bundles — DevTools-confirmed on a live hub): click 1 = button name `<varName>` with `stateAttribute=deleteGV` (opens the inline confirm), click 2 = button name `delConfirm` with `stateAttribute=deleteConfirm` (commits the removal). The `stateAttribute` value distinguishes the two clicks even though both target the `selectActions` page. Verify the removal via `statusJson` `appState.allLocalVars`. Used by `hub_set_rule` `removeLocalVariable`. |
| `*    /installedapp/ssr/<…>` | Classic server-side page render |
| `*    /installedapp/collapseCallback/` | Section collapse state |
| `GET  /installedapp/json/<id>` | Thin app summary (id/name/type/disabled/user) |
| `GET  /installedapp/statusJson/<id>` | App status JSON. For an RM rule, `appState.allLocalVars` carries the rule's local-variable map (`{<name>: {type, value}}`) (NOT `appSettings`); it lags a value the running rule sets until the rule's page renders, so for a Rule Machine 5.1 rule `hub_get_rule` and `hub_set_rule` read the rule's own `getAllLocalVars()` instead. `appState` also carries an app's `paused`, `stopped` and `private` (the private boolean) flags, which `hub_get_rule` reads from this one read along with the counts of `eventSubscriptions` and `scheduledJobs`; `hub_get_app_config(includeStatus: true)` returns the three lists for any app, credential-named `appState` values masked. Note `appState` is a **LIST** of `{name, value}` entries, so read it as `appState.find { it.name == "allLocalVars" }.value`; the entry is absent when the rule has no locals. The `setLocalVariable` action validates its target against this map (rule-local namespace), distinct from `setVariable`'s hub-global namespace. **`appSettings`** (verified 2.5.3.123) lists each setting as `{id, name, type, value, multiple, deviceList, deviceIdsForDeviceList, installedAppId, version}`; a device picker's `value` is `null` and its devices are in `deviceIdsForDeviceList` (`[9]`) and `deviceList` (`{"9": "<label>"}`). Deleting the device leaves the row with `deviceIdsForDeviceList: []` and `deviceList: null`. On an RM rule the setting's suffix is the native row id: `tDev<id>` a trigger, `rDev_<id>` a condition, `<name>.<id>` an action (`onOffSwitch.1`); trigger and condition ids share one counter, so a rule whose condition was added first has triggers 2 and 3. `hub_get_rule` builds `health.brokenRows` from these rows. `installedApp` carries `label`, `disabled`, `appType.name`/`namespace` and also the app type's `oauthClientSecret`, so only the first four are read. A Basic Rule that was never paused has no `paused` entry in `appState`. A missing app answers HTTP 404 `{"userMessage":"This app could not be found. Refresh the Apps list and try again."}` (seen live on 2.5.3.149; earlier firmware answered `{}`), which `_rmFetchStatusJson` reads as `{}`. |
| `GET  /dashboard/all?pinToken=<globalDashboardPinToken>` · `/dashboard/create` · `/dashboard/update?id=<id>` · `/dashboard/delete?id=<id>` | The Dashboards page's list and its save/delete (all GETs with query params; create sends `version=2.0`, update drops it; both answer `{success, id}`). Each list row carries `installedAppId`, `version` (`1.0` legacy Hubitat® Dashboard / `2.0` Easy), `name`, `deviceIds`, the tile toggles, `navigationSelection`, `dashboardPin`, `hsmPin`, `theme`, `localOnly` ("Local access only"; also a setting on `/installedapp/configure/json/<id>`), and `accessToken` — the page builds a legacy dashboard's URL `/apps/api/<id>/dashboard/<id>?access_token=<accessToken>` from it, and its edit drawer opens straight from the row. The `pinToken` is scraped from `/dashboard/select` and honoured only in that page's session. `hub_get_dashboard` reads a legacy layout with the row's token, and reads statusJson only when the row lacks the token or `deviceIds`. A legacy statusJson lists the `devicesPicked` setting only once devices have been picked, so a readable page without it means no devices. The create stores `showEdit` and `showNavigation` as true and drops `navigationSelection` whatever it is sent (an update stores them). An update stores a `navigationSelection` that is not an id as `0`, and saves the id of a dashboard that does not exist (this list leaves it out, the app's settings still show it), both with `success: true`. It also keeps the id of an installed app that is not a dashboard, in this list too, and shows no link for it. `0` as a sent id is the Home button. An update that omits `localOnly` turns it off, so `hub_update_dashboard` re-sends the stored value. `/dashboard/delete` answers `success:false` even on a real delete, and an app's `statusJson` answers 404 once it is gone, which is how `hub_delete_dashboard` confirms. |
| Legacy dashboard layout fields (`/apps/api/<id>/dashboard/<id>/layout`) | On 2.5.3.149, a new dashboard's layout holds `name`, `cols`, `rows`, `colWidth`, `rowHeight`, `gridGap`, `bgColor`, `fontSize`, `customColors`, `roundedCorners`, `noColors`, `clockMode`, `cloudRefresh`, `lanRefresh`, `localization`, `readOnly`, `tempScale`, `hsmPin`, `modesPin`, `tiles`. The page's editor (`/ui2/dashboard2/js/app.js`) also saves `iconSize`, `hideLabels`, `hideIconText`, `hideTextShadow`, `hideEvents`, `hide3dot`, `goBack`, `dateFormat`, `background`, `customCSS`. The hub stores any other field without an error and ignores it. A save ignores `hsmPin`, `modesPin`, `lanRefresh`, `readOnly` and `tempScale` (200, and the echo shows the stored values). It fills in a missing `gridGap`, and answers HTTP 500 when `cloudRefresh` is missing. `hsmPin` and `modesPin` are unsalted MD5 hashes of the app settings of the same names. |
| `GET  /installedapp/eventsJson/<id>` | Events history JSON |
| `GET  /activity/apps` · `/activity/devices` · `/activity/events?device=&app=&before=&id=` | The Activity page's feed (`vue-hub2-8734.min.js`; read on a C-7, platform 2.5.3.161, 2026-12-25). `apps` → `[{id, label}]` (string ids, labels with the hub's status markup); `devices` → `[{id, name, roomId, roomName, defaultIcon, switchType}]`; `events` → `{events:[{id, time (epoch ms), device, name, value, unit, type, oldest, producer:{href, key (APP-<id> or DEV-<id>), label, copyright}, requester, triggered}], more}`, newest first. The page filters with comma-joined `device` and `app` ids and pages with `before` and `id` (the last row's `time` and `id`), and sends `attributes=all` or `common`. `hub_list_device_events` reads `events?device=<id>&attributes=all` for each event's `producer` and `triggered`, joined to `/device/eventsJson` rows by `id` |
| `POST /installedapp/forcedelete/<id>/quiet` | Force-delete, no prompts |
| `GET  /installedapp/create/<typeId>` | Installs a built-in (system) app type by the id `/hub2/appsList` `systemAppTypes` lists it under -- what Apps > Add Built-In App does (`installApp` in `vue-hub2-apps.min.js`); 302 to the new instance's `configure/<id>` page. For an app the hub keeps to one of (Mode Manager), it redirects to the one it has. |
| `GET  /installedapp/createchild/<namespace>/<appName>/parent/<parentId>` | Server-creates a child app instance under a parent — a raw GET that 302-redirects to the new child's `configure/<id>` page. Used by the MCP server (`_rmCreateChildApp`) to instantiate classic child apps (Basic Rule, RM child, etc.). The Visual Rules Builder children are `Visual Rule Builder 1.0` / `Visual Rule Builder 2.0`: a 2.0 rule is created with `/app/createVisualRuleBuilder20Rule` instead, and a 1.0 child can never be saved since 2.5.3.158. CAVEAT: the platform HTTP client may auto-follow an ABSOLUTE `Location` and hand back 200 with no header; the child then exists but its id was lost |
| `POST /installedapp/disable` | Enable/disable an installed app — body `{id, disable:<bool>}` (`true` disables, `false` enables). Posted by `main.js` `enableApp()` and by the app details page (`vue-hub2-app-details.min.js`). Answers `{"result":<bool>}`, also for an app that does not exist. Used by `hub_set_app_disabled` (read-back verified via `/installedapp/json/<id>`) |
| `GET\|POST /installedapp/grouping/<parentId>` | A parent's child-app groups (Apps page). GET → `{success, message, grouping:{parent:{id,name}, groups:[{id,name,apps:[{id,name}]}], ungroupedApps:[{id,name}], childCount}}`; an unknown app answers HTTP 200 `{success:false, message:"Installed app not found"}`. POST `{groups:[{id:<int or null>, name, appIds:[int]}]}` answers the same shape and REPLACES the whole list: a group left out is removed, and `{}` removes them all. Refusals are HTTP 200 `success:false` (`App is not a direct child of this parent`, `An app can only appear in one group`, `Every group needs a name`, `App collection does not belong to this parent`, `Invalid child app id`). Duplicate names are accepted. `hub_set_native_app(operation='group')` (fw 2.5.3.152) |
| `GET  /hub/advanced/setAppType/<appId>/<appTypeId>` | Changes an installed app's type. Plain text, always HTTP 200: `done`, `App <id> not found`, `App type <id> not found`, `App type <id> is not a user app type`. It also says `done` for a BUILT-IN app, which it moves too. Only the stored type changes (`usedBy` in `/hub2/userAppTypes` shows it at once): every read and the running code stay on the old type until an app code save clears the hub's cache; saving the target type's unchanged source does. Settings and state are kept. `hub_set_native_app(operation='set_type')` (fw 2.5.3.152) |
| `GET\|POST /app/climateSchedulerJson/<appId>` | Climate Scheduler's editor; its classic page only redirects to `/app/climateScheduler/<appId>`. GET → `{document, revision, status}` (no `success`); another app answers `{success:false, message:"Climate scheduler not found"}`. POST `{document, revision}` → `{success:true, document, revision, status}`, or HTTP 200 `{success:false, errors:[...]}`: a stale or missing revision answers `Settings changed. Reload before saving.` Unknown document keys are kept silently (fw 2.5.3.152) |
| `GET\|POST /app/roomOccupancyLighting/<roomId>/config` | Room Occupancy Lighting, keyed by ROOM id. `{success, message, config}`; `config` is `{}` while off and for a room that does not exist. POST takes the whole config; `enabled:true` creates the room's child app, and `{"enabled":false}`, `{}` or a non-boolean `enabled` deletes it. An unknown room answers `{success:false, message:null}`. Turning it on can answer HTTP 500 (StackOverflowError) and still turn it on, and every later save answers 500 and is dropped until the new app's page (`/installedapp/configure/json/<appId>`) has rendered once, which writes the defaults over anything saved before it. That page has the same settings as inputs, so the MCP server uses this endpoint only for on and off. Only a read-back proves a write. Ids of missing devices and a `targetLevel` over 100 are stored; an unknown key is dropped (fw 2.5.3.152). While the child app is disabled, `config` keeps its settings but reads `enabled:false` with an `appId`, and a POST of `enabled:true` resets those settings and leaves it disabled |
| `GET  /installedapp/direct/<alias>` | NOT a Vue CRUD endpoint — a name-addressed 302 redirect chain: `direct/<alias>` → `create/<typeId>` → `configure/<instanceId>` (type ids vary per hub; the alias is the stable key). Get-or-create, so it doubles as a stable name→id resolver (fw 2.5.0.143) |
| `GET  /installedapp/direct/hubVariables` | Singleton: the chain lands on the SAME instance every visit. Its classic `hubVar` wizard was the variable-CRUD contract before `/hub2/variables` (next row); this server no longer uses it |
| `GET  /hub2/variables` · `POST /hub2/variables/{create,update,rename,remove,createConnector,removeConnector}` (JSON) | Native Hub Variables page, the only path `libraries/mcp-variables-lib.groovy` uses (verified on firmware 2.5.2.135). `GET` → `{"timeZone":"America/New_York","variables":[{"name":"V","type":"integer","value":"9","linked":false,"meshEnabled":false,"sourceName":"Local","sourceIp":null,"connectorId":8,"connectorLabel":"V","connectorType":"Variable","connectorOptions":["Variable","Illuminance","Humidity","Dimmer","Volume","ColorTemp"],"usedBy":[],"connectorUsedBy":[{"id":2,"label":"All Devices"},{"id":3,"label":"Devices without room"}]}]}`. `value` is TEXT for every type, so the tools keep reading typed values from `getAllGlobalVars()`/`getGlobalVar()` and take `connectorType`/`connectorLabel` (when `connectorId` is set), `meshEnabled` (→ `meshShared`, confirmed live after a Hub Mesh share), `linked` and `sourceName` (→ `sourceHubName` for a linked variable; not yet seen live), `usedBy`/`connectorUsedBy` (`[{id, label}]`: apps using the variable directly, or through its connector device) and `connectorOptions` from the rows. On a hub with the auto-generated Easy Mobile Dashboards, every connector's `connectorUsedBy` lists dashboards such as "All Devices"; a variable shared over Hub Mesh lists the hub's Hub Mesh app in `usedBy` (`{id, label:"Hub mesh"}`). The row has no DateTime `mode`: the kind is only in the stored value (date and time `2026-03-05T08:15:00.000-0500`; date only `2026-03-05T99:99:99.999-9999`; time only `9999-99-99T08:15:00.000-0500`, offset = the hub zone's offset when written).<br><br>`create` takes `{name, type, value}` with the native type names `integer`/`bigdecimal`/`string`/`boolean`/`datetime` (the tools' Number/Decimal/String/Boolean/DateTime). A DateTime adds `mode`: `"datetime"` with `date` (`yyyy-MM-dd`), `time` (`HH:mm`) and `value` (`yyyy-MM-ddTHH:mm` or the full stored form; the time is kept), `"date"` with `date` and `value:<date>`, or `"time"` with `time` and `value:<time>`. The hub stores the value TEXT as given when it accepts it (boolean `"TRUE"` stored `"TRUE"`, integer `"+7"` stored `"+7"`, bigdecimal `"1e3"` stored `"1e3"`; `getGlobalVar` returns `true`, `7`, `1000.0`), so the tools send canonical text; boolean `"yes"`, integer `"5.0"` and `"1.5"` are refused. An empty String value is accepted and persisted. An integer holds a Java Long (`"3000000000"` works; `"9223372036854775808"` is refused). `remove` and `removeConnector` take `{name, acknowledgeUse}`; `acknowledgeUse:true` is sent only for a forced delete of an in-use variable or connector, or a Hub Mesh linked variable. `remove` also deletes the variable's connector device. `createConnector` takes `{name, connectorType}`, which must be one of that row's `connectorOptions`.<br><br>`update` takes `{name, value, expectedValue}` (measured on firmware 2.5.3.123): `value` and `expectedValue` must be JSON strings (otherwise 400 "value must be text." / "expectedValue must be text."), and `expectedValue` must equal the row's current `value` text, else 409 "The value changed while you were editing. Reopen the editor and try again." (also when it is missing or null). The type check runs first (400 "The value does not match the variable type."), text over 1024 characters is 400 "Max global variable value size is 1024 characters.", and an unknown name is 400 "This variable no longer exists. Refresh the table.". The text is stored as sent, like `create`. A DateTime needs `mode` (else 400 "Select a date/time mode."); with mode `datetime` the `date`/`time` fields win over `value`, and the hub changes the kind (datetime/date/time) if a different mode is sent. Every applied update emits the location event `variable:<name>`. `rename` takes `{name, newName}` and answers 204; it keeps the value and the connector (the connector label follows), refuses a name in use (400 "A variable with this name already exists.") or an invalid one (the name-rule message), and accepts the same name or a case-only change. Events after a rename are under the new name; earlier ones stay under the old name. The rename repoints a Rule Machine rule's trigger, condition, set-variable target and `%name%` text to the new name, but not a running rule's subscription: its `statusJson` `eventSubscriptions` keeps the entry `{type, name:"variable:<old name>", handler, filter, subscriptionData}` (the fields the App Status page's subscriptions table shows, `vue-hub2-app-details.min.js` `AppEventSubscriptions`) until the rule's Done runs again. Pressing Done (`POST /installedapp/update/json` with `id=<rule>&_action_update=Done&_cancellable=true`) moves it to the new name, and a paused rule stays paused; a stopped rule has no subscriptions and Start subscribes from the renamed settings (maintainer's check on a C-7). `hub_set_variable(newName)` does this for each running or paused rule in `usedBy`.<br><br>Every successful POST answers HTTP 204 with an EMPTY body, and the hub has applied it by then. A refusal is HTTP 400 with `{"message":"..."}`; seen: "The value does not match the variable type.", "The name already exists or the value is invalid.", "Use a name of 1-255 characters without leading/trailing spaces, control characters, or quotes, backslashes, ~, [, ], :, <, >.", "value must be text.", "This variable no longer exists. Refresh the table.". A value set is one `update` POST carrying `expectedValue`; an increment sends one per attempt and retries on 409, up to five attempts. The tools treat a 2xx answer whose body is not JSON (an HTML login page, say) as an unknown outcome; an empty body or a JSON body is taken as the hub's answer (a JSON body with `error` or `success:false` is a failure). |
| `GET  /hub2/swapDevice/devices` | Devices the hub offers for swapping: `[{id, name, room, features:["Switch"], displayCapabilities, dashboardTypes, defaultIcon, currentStates}, ...]`. App-owned child devices are left out (live, fw 2.5.3.149) |
| `GET  /hub2/swapDevice/{original}/{replacement}` | Swap review: `{original:{id, name, features, apps:[{id, name}]}, replacement:{same}, token}`. Read-only; the token stays the same until either device or its apps change. `apps` includes the automatic dashboards. 409 `{message}`: `Choose two different eligible devices.` (same, unknown or app-owned device), `These devices no longer share a supported function.` Feeds `hub_call_device_swap(review=true)` |
| `POST /hub2/swapDevice/{original}/{replacement}` | Runs the swap. Send the review's token in the header `X-Hubitat-Swap-Review`, no body. 200 repeats the review, still with the names from BEFORE the swap; the two records have exchanged label and network id, and app references stay on their ids. 400 `Review the swap before confirming it.` (missing or malformed token), 409 `The devices or their apps changed. Review the swap again.` (token of another pair, already used, or stale after e.g. a rename); neither changes anything. Backs `hub_call_device_swap` |
| `GET /device/fullJson/{deviceId}` | Native device document. On firmware 2.5.1.181, `device.lastActivityTime` is an offset-bearing timestamp such as `2026-09-10T16:24:59+0000`; `device.currentStates` is a map keyed by attribute name. Numeric entries carry string `value` (e.g. `"37"`), `dataType: "NUMBER"`, and numeric `numberValue: 37`; enum entries carry string `value` and `dataType: "ENUM"`. `device.data` is a map of saved data values, including strings with leading zeroes. Confirmed through native JSON, MCP reads and Chrome on a throwaway dimmer. Unset attributes may be absent; this is not a complete driver attribute declaration. |
| `POST /device/runmethod` (JSON) | `{id: <numeric deviceId>, method: <command>, args: [...]}`. The native command path also accepts `method: "updateDataValue", args: [{type: "STRING", value: key}, {type: "STRING", value}]`; firmware 2.5.1.181 saved `"0007"` unchanged in `device.data` through this path. The hub converts text to the declared type of the argument for `NUMBER`, `DATE` and `COLOR_MAP` (JSON text), and hands the driver plain text for every other type. A raw JSON object or array is given to the driver as its Groovy text (`[a:1]`) unless the type is `COLOR_MAP`, so the hub's device page sends `JSON.stringify(...)`. For a disabled device it answers success and runs nothing (2.5.3.161). Verify independently with fresh `/device/fullJson`; a request failure does not prove that a command had no effect. |
| `GET  /device/getReplacementOptions/{deviceId}` | The Vue device "Replace" flow's candidate read. Returns a JSON array of compatible replacement devices: `[{id, name, deviceTypes:[...]}, ...]` (live-probed fw 2.5.0.157). Read-only. Feeds `hub_call_device_replace(listOptions=true)` |
| `GET  /device/replace?oldId={X}&newId={Y}` | The Vue device "Replace" commit (re-point device X onto Y's hardware). Returns `{success, message?}`; on success the Vue sets `replacedDeviceId = oldId` — i.e. the OLD device id and ALL its app/rule references are PRESERVED (distinct from `swapDevice`, which keeps both devices and exchanges their identities -- label, name, network id, state -- leaving every app reference on its id; live-verified on fw 2.5.2.129). Backs `hub_call_device_replace` |
| `GET  /device/drivers` | Full driver-type catalog → `{drivers:[{id, version, name, namespace, author, type(`sys`\|`usr`\|`dep`), category, ...}]}` (935 on the test hub: `sys`=built-in incl. the `Virtual *` drivers, `usr`=user). The superset of `/hub2/userDeviceTypes` (which lists only `usr`). Feeds `hub_list_drivers(include='all')`; each `id` is the deviceTypeId for `hub_create_device`. The projection buckets `usr`→user, `Virtual *`→virtual, else→system, and skips `type=='dep'` / `category=='Hidden'`. Read-only. |
| `GET  /device/setShowOnHome?deviceId=&show=<bool>` | Per-device Home-page / status-bar flag → HTTP 200 (empty body). Not used by the tools: the device page saves Home visibility with its Preferences save (`POST /device/preference/save`, below), which `hub_update_device` uses. |
| `GET  /device/setDefaultCurrentState?id=&currentState=<attr\|"">` | Sets the Status-column attribute (`""`=None) → `true`, `false` for an unknown attribute. Not used by the tools: the Preferences save carries it. |
| `POST /device/preference/save` (JSON) | The device page's Save Preferences: `{deviceId, showOnHome, defaultCurrentState, commandRetry, preferences:[{name,type,value}]}` with numeric deviceId → `{success, message}`. Rows are a delta (an empty value deletes that setting; unnamed settings are untouched). The three pane controls are always written (absent → false/empty), so send their current values. Runs the driver's `updated()`. A List `value` (what the Vue sends for a multi-select) is stored comma-joined (`red,blue`) and the driver then reads one String; a JSON-array string (`["red","blue"]`) is stored as such and the driver reads a List (live-verified 2026-10-29 on a C-7, firmware 2.5.2.135). `hub_update_device` sends the JSON form. |
| `POST /device/disable` (JSON) | `{id: <numeric deviceId>, disable: <boolean>}` with `Content-Type: application/json`; `true` disables and `false` enables. Vendored Vue `setDeviceDisabled` sends JSON. Confirmed on firmware 2.5.1.174 by full E2E run 34412046413: child, selected standalone and native-bypass configuration fixtures were disabled, independently observed through fresh `/device/fullJson`, then restored. HTTP success alone does not prove the flip. |
| `GET  /device/availableTags` | JSON array of tag strings — the hub's GLOBAL tag pool (`[]` when none). Autocomplete only. Tags are set by the Device Info save (`tags=a,b` in `POST /device/update`) or `GET /device/setTags/<id>?tags=a,b` (→ `{}`; empty clears; live-verified 2026-10-29). |
| `POST /device/update` (x-www-form-urlencoded) | The device page's Device Info **Save** → `{"status":"success"}` or `{"status":"failure"}`. The hub rebuilds the device from the posted fields, so send every current value; an omitted field stays null (sending `""` stores an empty value instead). Home visibility and the Status attribute are kept (live-verified 2026-10-29). Fields: `name, label, zigbeeId, maxEvents, maxStates, spammyThreshold, deviceNetworkId, deviceTypeId, deviceTypeReadableType, roomId, meshEnabled, retryEnabled, meshFullSync, homeKitEnabled, locationId, hubId, groupId, dashboardIds, tags, defaultIcon, notes, id, version, controllerType`; booleans true→`on`. `roomId=0` clears the room; `dashboardIds` is the full comma-joined selection. An out-of-range limit (events/states 1-2000, threshold 100-2000) is stored as null (live: `maxEvents=5000` read back null). `hub_update_device` sends every Device Info field through this one request. |
| `GET /device/createVirtual?deviceTypeId=&deviceLabel=&room=<roomName>` | Creates a device from a built-in or a user driver → `{success, deviceId}` (fw 2.5.3.161). It applies the label and the room NAME; a room name it does not know is ignored and the device is made without a room. A driver type it cannot use answers `{"success":true,"deviceId":0}` and creates nothing, so a `deviceId` of 0 is a failure. Creating from a radio driver makes a software record, not a paired device. Do not send a second create after an ambiguous failure. Backs `hub_create_device`. |
| `GET  /device/updateLabel?deviceId=&label=` · `/device/updateRoom?deviceId=&room=<roomName>` · `/device/setRoom?deviceId=&roomId=` | Label / room setters. `updateLabel` → `true`; `updateRoom` is keyed on the room NAME and SILENTLY CREATES a room for a name it doesn't match; `setRoom` (the device list's room dialog) takes the id, `roomId=0` clears, → `{success}` (live-verified 2026-10-29). Not used by the tools: `hub_update_device` sends label and `roomId` in the Device Info save, and `hub_create_device` passes the label and room to the create (`/device/createVirtual`). |
| `POST /room/save` (JSON) · `GET /room/delete/<id>` | Room create/update/delete, as the Vue `CreateNewRoomDialog` and `RoomDetailsDrawer` send them. Save body `{roomId, name, deviceIds: [<int>...]}`: `roomId: 0` creates and answers `{"roomId": <new id>}` (the dialog reads `roomId` from the response); an existing id updates name and device list together (the list is wholesale; a device listed moves out of its previous room) and answers `{"roomId": <id>}`; an unknown device id answers `{"error":"Invalid room or device ids"}` with HTTP 200 and saves nothing. An id that does not exist ALSO answers `{"roomId": <that id>}` and changes nothing, so check the id first. Delete is a plain `fetch` GET with an empty 200 body, also for an unknown id; `POST /room/delete/<id>` answers 405. Duplicate room names are accepted. Live-verified 2026-11-11. The in-process room list (`getRooms()`) KEEPS a deleted device's id in its room while `/hub2/devicesList` drops it, so re-saving that room's list is refused with the same `Invalid room or device ids` until the id is left out (live-verified 2026-11-15). The list drops such ids on its own later: on a C-7, deleting another room cleared a deleted device's id from every room, while a refused save and plain reads left it in place. Used by `hub_create_room`, `hub_update_room` (when it sets `deviceIds`, and for a rename to a name under 3 characters), `hub_delete_room`. |
| `GET  /room/updateName?id=<roomId>&name=<urlencoded>` | Renames a room without a device list in the request, so it cannot undo a device change made meanwhile. Answers `{"success":true,"message":null}`; `{"success":false,"message":"Room not found"}` for an unknown id; `{"success":false,"message":"Room name is too short"}` for a name under 3 characters, including an empty one (`POST /room/save` accepts a 2-character name). Accepts a name that duplicates another room's; URL-encoded `'` and `&` arrive intact. Live-verified 2026-11-13. Used by `hub_update_room` for a name-only update to a name of 3 or more characters; a shorter name goes through `POST /room/save` with the room's current device list, which can undo a device change made meanwhile. |
| `GET  /hub/compatibleDevices` | Hubitat's compatible-device catalog, which the hub fetches from the cloud — a JSON array (~1083 entries, ~1MB) of `{brand, name, deviceType, productNumber, protocol, driverName, deviceTypeId, appTypeId, integrationAppName, supportedHubs, joinInstructions, excludeInstructions, factoryResetInstructions, notes, additionalHardware, affiliateLink, zwaveAllianceId, zwaveAllianceXml, id}` with HTML pairing/exclude/factory-reset instructions. The hub fetches it from the cloud: an empty catalog (`[]`) usually means the hub could not reach the cloud. This is what the Vue "instructionSearch" page renders. Read-only. Backs `hub_get_compatible_devices` (filtered + paginated). |
| `GET  /installedapp/deleteDevice/<appId>/<deviceId>` | Deletes a device through its parent app. No 2.5.3.149 page calls it. → `{"error":false}`, or `{"error":true,"errorMessage":"device N not found"}`. It does NOT check that `appId` is the parent: take the parent from `parentApp` in `/device/fullJson`. `hub_delete_device` uses it for app children (fw 2.5.3.149). |
| `GET  /device/mqttImport/sourcesJson` · `capabilitiesJson` · `{ha,zigbee,tasmota}/detectedDevicesJson?sourceKey=` · `manual/sourceTopicsJson?sourceKey=` · `manual/manualDeviceJson?deviceId=` | MQTT device import reads; the connections come from the built-in MQTT Import Integration app. `sourcesJson` → `[{sourceKey, alias, brokerUri, connected, observedTopicCount, discoveredDeviceCount, discoveredZigbee2MqttDeviceCount, discoveredTasmotaDeviceCount}]` (`[]` with no connection); `capabilitiesJson` → `[{name, attributes, attributeDetails:[{name, values, defaultValueMappings:{value: payload}}], optionalAttributes, optionalAttributeDetails, commands}]`; `sourceTopicsJson` → `{sourceKey, topics:[...]}`; `manualDeviceJson` → `{deviceId, label, sourceKey, rootTopic, capabilities, stateMappings, stateValueMappings, commandMappings, commandPayloads}`, or `{"error":"Manual MQTT device not found"}` with HTTP 200; `detectedDevicesJson` → `{sourceKey, devices:[...]}` and does NOT check the sourceKey (an unknown one returns an empty list), so check it against `sourcesJson`. ha rows: `sourceId, label, imported, importedLabel, deviceId, components, vendor, model, firmware`; zigbee rows: `rootTopic, friendlyName, ieeeAddress, vendor, model, label, capabilities, exposedProperties`; tasmota rows: `rootTopic, commandPrefix, relayCount, discoveryTopic, hostName, mac, model, firmware, label, capabilities`; both also carry `imported, deviceId, importedLabel`. Live-verified 2026-12-15. Backs `hub_create_device(mqttRead)`. |
| `POST /device/mqttImport/ha/importDevices` · `{zigbee,tasmota,manual}/saveDevice` (JSON) | MQTT device import writes, from the vue `c-*-mqtt-import` pages. ha: `{sourceKey, sourceIds:[...], labelsBySourceId:{id:label}}` → `{success, devices:[{sourceId, deviceId}], error}`; an unknown sourceId answers `success: false`, but the ids listed before it are still created, and importing a row again returns the device it already has. zigbee: `{sourceKey, rootTopic, label, capabilities}`; tasmota: `{sourceKey, rootTopic, commandPrefix, relayCount, label, capabilities}`; manual: `{sourceKey, rootTopic, label, capabilities, stateMappings, stateValueMappings, commandMappings, commandPayloads, deviceId?}` (deviceId edits an existing manual device; `stateMappings` is topic to attribute; `stateValueMappings` is topic to `{payload: value}`, the opposite way to `defaultValueMappings`). Validation errors answer HTTP 200 with `error`. → `{success, deviceId, error}`. Only ha checks the sourceKey: zigbee and tasmota create the device for an unknown one, save a rootTopic that is already imported as a second device, and accept any whole `relayCount` (detected tasmota rows can report 0); manual refuses with the mappings it lacks ("Each selected command must be mapped: setCoolingSetpoint, setHeatingSetpoint"), but not for every capability: `ThermostatSetpoint` asked for no state mapping and not for `setThermostatSetpoint`; an unknown capability is refused by name. Backs `hub_create_device(mqttImport)`. |
| `GET  /hub/advanced/databaseAlertThreshold` · `/hub/advanced/databaseAlertThreshold/<n>` | The hub's large-database alert threshold, plain-text MB. Its default, `300`, is outside the 50..250 range the setter accepts: the setter takes `<n>` in the path and refuses any other value (the reply says valid values are 50..250). Probed live on firmware 2.5.3.149. Read by `hub_get_metrics` and `hub_get_info` (`databaseAlertThresholdMB`, which `databaseWarning` is measured against) |
| `GET  /hub/advanced/cpu1min` · `/hub/advanced/cpu5min` · `/hub/advanced/cpu15min` | CPU load averages over 1, 5 and 15 minutes, each a plain-text number. Read-only. The 5 and 15 minute ones feed `hub_get_metrics` `cpuLoad5min`/`cpuLoad15min`; `cpuLoad1min` comes from `/hub/cpuInfo` |
| `GET  /hub/cpuInfo` | Plain text `Processors <n>` then `Load Average <x>` on separate lines, e.g. `Processors 4` / `Load Average 0.11`; the load average repeats `cpu1min`, and there is no JSON form. Read-only. Feeds `hub_get_metrics` `cpuCount` and `cpuLoad1min` |
| `GET  /hub/advanced/getTableRowCounts` | CSV with a `Name,Size,Rows` header, one line per database table, largest first; `Size` is in bytes (e.g. `FINGERPRINT` 181594 bytes with 1385 rows). Read-only. Feeds `hub_get_metrics(includeTableRowCounts=true)` (`sizeBytes`), which finds the three columns by their header names |
| `GET  /hub/advanced/deleteAppJobs/<appId>`, `GET  /hub/advanced/deleteDeviceJobs/<deviceId>` | Delete every scheduled job of one app or device at once; system jobs are untouched. Reply `done, please reboot hub` for ANY id, including ids that do not exist and non-numeric ones, so the reply says nothing about what went (probed live, 2.5.3.149). No tool uses them: `hub_delete_logs(mode='scheduledJobs', appId\|deviceId)` reads the owner's jobs from `/logs/json` `jobs` (each row's `link` names its owner) and sends `/hub/advanced/deleteScheduledJob?id=<jobId>` for each, whose reply says what happened to that job (its own row below) |
| `GET  /hub/forceGC` | Runs a Java garbage collection; replies `{"message":"DONE"}`. The effect shows in the `Free Java` column of the memory history, not in free OS memory (probed live, 2.5.3.161). `hub_call_gc` |
| `GET  /hub/advanced/deletePastLogs` | Empties the past log; replies `done, reboot hub to restart logging`, and the hub writes no new past-log rows until it reboots (probed live, 2.5.3.149). `hub_delete_logs(mode='past')` |
| `GET  /hub/advanced/resetDeviceRuntimeStats` | Replies `ok`; every `/logs/json` `deviceStats` row keeps its place with total and count 0, `appStats` untouched (probed live, 2.5.3.149). `hub_delete_logs(mode='deviceRuntimeStats')` |

## Firmware 2.5.2 endpoints (platform 2.5.2.129)

Read from the 2.5.2 chunks and probed read-only on a C-8 running 2.5.2.129. Writes that
touch a radio, restore a backup or flash firmware were taken from the chunks only.

| Endpoint | Notes |
|---|---|
| `GET  /hub/alertsJson` | The alert feed the shell polls every 15 s: `{alertItems:[{key, message, version?, dismissible, detailed}], alertMessages, headerMessages, databaseSize, lastCloudBackupMessage, spammyDeviceDetails, maxEvents, maxStates}`. A superset of `/hub2/hubData` `alerts`, which on .129 dropped the boolean alert flags. A pending update is the `PLATFORM_UPDATE_AVAILABLE` item, whose `version` is the build. Feeds `hub_get_info(includeHealthAlerts)`, `hub_get_metrics` `healthAlerts`, `hub_get_memory_history` `activeAlerts` and `platformUpdate` |
| `GET  /hub/dismissAlert?key=&version=` | Dismisses one alert (`version` only when the item has one). Replaces `/hub/dismissPlatformUpdate` and `/hub/dismissWeakZigbee`. `hub_set_system_settings(dismissAlert)` |
| `GET  /hub/subscriptions/json?t=` | `{loaded, updatedAt, hubProtect, remoteAdmin, cloudExtend, fullLocalBackup, remoteAccessOwner, hasAvailableTrial, fullLocalBackupSupported}` (`remoteAccessOwner` is a plain boolean) on 2.5.3.158; each subscription is `{isActive, pendingCancellation, end_ts, trialAvailable}`. `POST /hub/subscriptions/refresh` (body `{}`) re-reads them from the cloud. `hub_get_info(includeSubscriptions)` |
| `GET  /logs/cloudCalls/json` | Per-app cloud calls: `{apps:[{id, name, installed, total, currentHour}], hours:[{appId, hourStart, count}], timeZone, startedAt, generatedAt}`. `/logs/json` `deviceStats[]`/`appStats[]` gained `cloudCallCount`. `hub_get_logs(mode='cloudCalls')` |
| `GET  /logs/eventsJson` | Location events tab of the Logs page: a JSON array of event rows `{id, name, value, unit, descriptionText, date (ISO with offset), source, type, isStateChange, ...}`, newest first. `hub_get_logs(mode='locationEvents')`. HSM's `disarm` also arms every enabled HSM rule when HSM's own `rulesArmed` flag is not `true` (`hsmRules` events). HSM sends its alerts here as `hsmAlert` events (observed values `intrusion`, `intrusion-delay`, `arming`, `water`, `rule`, `cancel`; cancelling a rule alert sends `hsmRule` `cancelRuleAlerts` instead) and each rule's state as `hsmRules` (`armedRule`, `disarmedRule`); the SDK's `location.hsmAlert` stays null during an alert. The list stops at 1,000 rows, so `hub_get_hsm_status` `lastAlert` asks the SDK's `getLocationEventsSince("hsmAlert", since, [max: 1])` instead |
| `GET  /hub/eventsJson` | Hub events tab (reboots, `lowMemory`, startup): same row shape as location events. `hub_get_logs(mode='hubEvents')` |
| `GET  /hub/advanced/deleteScheduledJob?id=<group.name>` | The Logs page's Delete button on a scheduled job; replies `done`, `job does not exist`, `invalid id` or `missing id` as plain text. The page offers it for every job except `system.*`. `hub_delete_logs(mode='scheduledJobs')` |
| `POST /hub/reboot` | The Reboot dialog's request: JSON body `{"rebuildDatabase": bool, "purgeLogs": bool}` (its two advanced options; both off is a plain reboot); replies `{"message":"Hub rebooting"}`. `hub_reboot` sends it |
| `GET  /hub/backup/statusJson` | Adds `fullLocalBackupInProgress` beside `backupInProgress`, `cloudBackupInProgress`, `restoreInProgress`, `cloudRestoreInProgress` |
| `GET  /hub2/backup/json` | Adds `hasFullLocalBackup`, `fullLocalBackupSupported`, `fileManagerBackupExcludedCount`, `lastNetworkBackupMessage`, `lastCloudBackupSuccess`, `lastCloudBackupDegraded`, `zwaveJsEnabled`, `zigbeeDisabled`, `zwaveDisabled`, `freshDatabase` |
| `GET  /hub2/localBackups` | Entries carry `fileSize` (text, e.g. `"3 MB"`), `fullBackup`, `hasZWave`, `hasZigbee`, `platformVersion`. A full backup is `full_<scheduled\|manual>_<hubUID>_<model>_<build>_<time>_<...>.tar.gz` |
| `POST /hub2/createLocalBackup?full=<bool>` | Creates a local backup and answers `{success, message}` once it is written and listed (6-15 s for a database; 2.5.3.161). A GET answers 404. Refusals answer at once: `Backup or restore is already in progress. Please wait and try again.`, or `Full local backup is not available on this hub.` without the subscription. A caller that stops waiting does not stop the backup. A full backup that fails answers a generic sentence and raises the `FULL_LOCAL_BACKUP_FAILED` alert (next row). Backs `hub_create_backup` |
| `GET  /hub2/createFullLocalBackup` | The LAN page's create-and-download form: writes a full local backup and streams the `.tar.gz` back, like `/hub/backupDB` does for the database; not used by this server. The entry is listed while the archive is still growing (2 of 24 MB, 8 s before the end on a C-7); `fullLocalBackupInProgress` in `/hub/backup/statusJson` is true from under a second after the request until it is complete. The hub then deletes the previous full backup made this way; the scheduled one stays. With too little free disk space it answers HTTP 500 and raises a `FULL_LOCAL_BACKUP_FAILED` item in `/hub/alertsJson` whose `message` gives the bytes required and available; the alert clears after the next successful full backup |
| `POST /hub2/uploadFullLocalBackup` (multipart `uploadFile`, `.gz`, 150 MB max) then `GET /hub2/restoreFullLocalBackup?suppressZWaveFirmwareMismatchHubNewer=&restoreZb=&restoreZw=&restoreFiles=&deleteExistingFiles=&t=` | Full restore. The answer is `{success}` (hub reboots; a failure adds `message` and the per-part flags `database`, `zigbee`, `zwave`, `fileManager`), or `zwaveFirmwareMismatchBackupNewer`, `zwaveFirmwareMismatchHubNewer` (retry with the suppress flag), or `zwaveStackMismatch` with `backupZWaveStack` / `activeZWaveStack` / `zwaveStackMismatchMessage`. The upload answers `{success, message, backup}` with the same `backup` object as the inspect below. With `&fileName=<name>` the restore takes a saved backup from the hub's own storage, whatever its size (21.6 MB in 25 s). The part flags are not to be trusted, as for a cloud restore |
| `GET  /hub2/inspectSavedFullLocalBackup?fileName=` | What a saved full backup holds: `{success, message, backup:{type, hubUID, hubVersion, platformVersion, createTime, createTimeOrig, hasZWave, hasZigbee, hasThreadSettings, hasFiles, fileManagerStatus, fileManagerDegraded, fileManagerExcludedCount, zWaveDetails:{hasZWave, sameHub, activeZWaveFormat,...}, localBackupName}}`. Unknown name: `The selected full local backup is no longer available.` Read by `hub_restore_backup(scope=hub_local)` before a full restore |
| `GET/POST /hub2/networkBackup/settings`, `POST /hub2/networkBackup/test` | Network-share copy of full backups: `{enabled, networkPath, username, password}` (the GET returns the password; the MCP server never does). Both POSTs take the same JSON and answer `{success, message}`. Without the subscription the GET answers HTTP 403, `{"success":false,"message":"Full local backup subscription required."}` |
| `POST /hub2/downloadCloudDatabaseBackup`, `POST /hub2/downloadCloudFilesBackup` | Form body `{fileName: <cloud path>, password}`; the body is the `.lzf` database or the File Manager `.tar.gz`. `hub_create_backup(cloudDownload)` saves it to File Manager |
| `GET  /hub/fileManager/json?folder=` | Lists a subfolder. Entries carry `type` (`file`/`dir`) and `backupIncluded`; the response adds `freeSpace` and `backupSelection.excludedFiles` (files over the full backup's 100 MiB limit) |
| `POST /hub/matter/pairWithNetworkCredentials` | Matter pairing on 2.5.2, JSON `{setupCode, ssid, password}`; replaces `GET /hub/matter/pair?setupCode=`, which no 2.5.2 chunk references. Answers `{nodeId, error}`; nodeId `"0"` is a failure. The UI starts from `selectedSsid` and sends the `passwordPlaceholder` (only when that SSID is `storedSsid`) from `GET /hub/matter/wifiCredentials` (`{availableNetworks, selectedSsid, storedSsid, hasStoredPassword, passwordPlaceholder}`, never the password) to reuse the stored password. `GET /hub/matter/cancelPair?nodeId=` stops a pairing |
| `GET  /hub/zwave2/enable`, `/hub/zwave2/disable` | Switch to Z-Wave JS / back to the legacy stack; the hub reboots. `zwaveDetails/json` carries `zwaveJS`, `zwaveJSInstallationValid` (there is no `zwaveJSAvailable`: it was missing on a C-7 and on hubs on each stack), `zwaveJSReady`, `zwaveJSVersion`, `updateInProgress`, `zwaveLocalBackupEntitled`, and per-node `interviewComplete` / `interviewStage` |
| `GET  /hub/zwave2/updateStatus` | `{updateInProgress, zwaveJSReady, zwaveJSVersion, interviewStatus:{totalNodes, completedNodes, pendingNodes, nodes}}` |
| `GET  /hub/zwave2/reinterview?node=`, `/hub/zwave2/nodeDetails?node=`, `/hub/zwave2/linkReliability/status?node=` | Z-Wave JS node re-interview, interview + command-class details, and link-test status |
| `POST /hub/zwave2/linkReliability/start` `{nodeId, rounds, intervalMs}` · `/abort` `{nodeId}` | Link reliability test (UI defaults 10 rounds, 1 s) |
| `POST /hub/zwave2/ccCommand` | `{nodeId, endpoint, commandClass, methodName, args}`; `args` is the positional list, or `[{…}]` for an object-style method |
| `GET  /hub/zwave/localBackup/status` | `{available, entitled, firmwareVersion, zwaveJSVersion}`; `available` needs Z-Wave JS |
| `POST /hub/zwave/localBackup/create` → `{success, jobId}`; `GET …/job/<id>` → `{stage, percent, message, report?}`; `GET …/download/<id>` | Z-Wave network backup. Stages end at `DONE`, `READY` (an inspected import) or `FAILED` |
| `POST /hub/zwave/localBackup/upload` (multipart `uploadFile`, 100 MB; `.tar .gz .tgz .zip .bin .bkp`) → `{success, importId}`; `POST …/securityKeys/<importId>` `{securityKeys:{S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl}, securityKeysLongRange:{S2_Authenticated, S2_AccessControl}}`; `POST …/restore/<importId>` `{confirmation:"RESTORE"}` → `{success, jobId}` | Z-Wave network import and restore |
| `GET  /hub/zwave/deviceFirmware/{details,available,progress,batchCandidates}?nodeId=` · `GET …/batchProgress` | Firmware updater reads (`available` lists firmware-service updates with an `updateId`; batches need Z-Wave JS) |
| `POST /hub/zwave/deviceFirmware/startAvailable` `{nodeId, updateId}` · `startBatch` `{sourceNodeId, target, fileName, nodeIds, inactivityTimeoutSeconds}` · `startAvailableBatch` `{sourceNodeId, updateId, nodeIds, inactivityTimeoutSeconds}` · `abortBatch` `{}` | Firmware updater writes. 2.5.2 refuses device firmware updates over Remote Admin |
| `GET  /hub/zigbee/getDevicesJson` | `{status, devices:[{id, zigbeeId, name, lastMessage}]}`; `lastMessage` is epoch ms or null. Not used: `/hub/zigbeeDetails/json` already lists the devices in `zigbeeData.devices`, which `hub_get_radio_details` returns |
| `GET  /hub2/appsList` | `systemAppTypes[]`, `userAppTypes[]` and every `apps[].data` carry `deprecated` (Device Firmware Updater and the legacy Sonos Integration on 2.5.2) |
| `GET  /hub2/appsList` | every instance node's `apps[].data.appTypeId` (children included) is the app type's code-class id: the Apps page renders the "User" badge link as `/app/editor/${node.data.appTypeId}` and keys `appTypeMenuById[data.appTypeId]` on it. Community child app types are listed in `userAppTypes[]` like any other type; some built-in child types (Rule-5.1, Thermostat Controller 2.0, …) carry their own id that `systemAppTypes[]` omits, which is why the page falls back to the parent's menu for them. `hub_list_apps(scope='instances')` surfaces it as `appTypeId` |
| `GET  /developer-docs/index.json`, `/developer-docs/<pageId>.json` | The on-hub Groovy API documentation (`/hub/developerDocumentation`): the index (~4.6 MB, 1,769 pages, 15 guides linking to docs2.hubitat.com) and one page per class with `descriptionMarkdown` per method. `hub_get_tool_guide(platformApiSearch / platformApiPage)` |

## Firmware 2.5.3 endpoints (platform 2.5.3.149)

Read from the 2.5.3.149 chunks `vue-hub2-network-settings`, `vue-hub2-hub-certificate`,
`vue-hub2-software-update`, `vue-hub2-command-retry-drawer` and `vue-hub2-hub-details-drawer`,
and probed read-only where noted. The 2.5.3.161 copies in this folder hold the same paths.

| Endpoint | Notes |
|---|---|
| `GET  /hub/advanced/getLimitedAccessAddressesJson` | Settings > Network access limits: `{supported, enabled, mode:"unrestricted"\|"addresses"\|"subnets", entries:[...], clientAddress}` (probed live). `clientAddress` is the requester, so for the MCP server always `127.0.0.1`. `hub_get_info(includeNetwork)` `network.accessLimit` keeps `{mode, entries, enabled}` |
| `POST /hub/advanced/limitAccessJson` | Form body `mode=<mode>&entries=<entries joined by "\n">` (empty for unrestricted; entries sent with `unrestricted` are dropped and answered `{success:true}`, probed live, 2.5.3.161). Subnets must be `/24` to `/32`; anything wider, or with no prefix, is refused with `Invalid subnet: ...` (probed live, 2.5.3.149). Answers `{success, message, code}`; the page treats `!ok \|\| !success` as a refusal, and `code: "CURRENT_CLIENT_EXCLUDED"` (plus `clientAddress`) when the list would exclude the requester; a POST from the hub itself (127.0.0.1) is not refused that way even when the list leaves 127.0.0.1 out, and its own loopback calls keep working under the limit (probed live, 2.5.3.149). The hub validates the mode and the entries: an unknown or empty mode answers `Choose an access mode.`, a bad entry `Invalid IPv4 address: <entry>`, and neither changes the setting. `hub_set_system_settings(accessLimit)` |
| `GET  /hub/advanced/certificateJson` | Hub Certificate page: `{sslEnabled, expiredCertificateFallback, certificate, privateKey}`. The MCP server reads only `sslEnabled` (`hub_get_info(includeNetwork)` `network.uiSslEnabled`) |
| `POST /hub/toggleUISSLEnabled` | JSON `{"toggleSSLEnableFlag": bool}`; success when the reply's `status` is `"success"`, after which the page redirects to the other scheme. `hub_set_system_settings(uiSsl)` |
| `GET  /hub/advanced/setRestartBonjour/<true\|false>` | The network page's scheduled Bonjour restart switch; read back as `/hub2/networkConfiguration` `restartBonjourOnSchedule`. `hub_set_system_settings(restartBonjour)` |
| `GET  /hub/cloud/checkForUpdate` | `status` is `UPDATE_AVAILABLE` (with `version`, `upgrade` (bool), `releaseNotesUrl`, `beta`, `hubCount`, `accountEmails`) or `NO_UPDATE_AVAILABLE`, among others; the page requires a string `status`. `upgrade` false means the offered version is older than the running one (the page warns of a downgrade). Under 1 s on a C-7 with internet; on a hub without it the first call took about 10 s, then answered `NO_UPDATE_AVAILABLE` |
| `GET  /hub/cloud/checkUpdateStatus` | `{status, percent?}` (`{"status":"IDLE"}` live). The page treats `IDLE` and `RUNNING_LATEST` as idle; in progress: `DOWNLOAD_STARTED`, `DOWNLOAD_IN_PROGRESS`, `DOWNLOAD_FINISHED`, `DOWNLOAD_VERIFY`, `EXTRACT_IN_PROGRESS`, `EXTRACT_FINISHED`, `UPDATE_STARTED`, `CANCELING_UPDATE`; finished: `DOWNLOAD_FAILED`, `UPDATE_FAILED`, `UPDATE_CANCELED` |
| `GET  /hub/cloud/firmwareStorage` | `{busy, canUpdate, lowSpace, versions:[{version, deletable, ...}], ...}`. The page starts an install only when `canUpdate` is true, and treats `busy` as an update in progress. `hub_update_firmware` checks both; `hub_get_info(includeUpdateStatus)` asks `checkForUpdate` only while `busy` is false |
| `GET  /hub/cloud/updatePlatform?allHubs=&purgeLogs=&version=` | Starts the install of `version` (the page's "update all hubs" and "purge logs" toggles, both default false). Success is `success === true \|\| success === "true"`, else `message`. `hub_update_firmware` sends `allHubs=false&purgeLogs=false` |
| `/dashboard/devices` `retryAvailable`/`retryEnabled`, `GET /hub/commandRetryController/setDevices?ids=` | Command retry is per device in the UI (command-retry drawer); no chunk offers a hub-wide switch. Per-device retry is `hub_update_device(retryEnabled)` |
| `/location/updateTimeJson`, `/location/zipcodelookup/<zip>`, `/hub/register`, `/hub/blinkLED` | Also used by the Hub Details drawer |

## Working with the files

String literals survive minification, so `grep` is the fastest way to find a
data shape. To read control flow:

- `prettier --parser babel <file> > <file>.pretty.js`
- `npx webcrack <file> -o <out>/` — splits a webpack/Vite bundle into modules
- `npx humanify` — LLM-renames mangled identifiers (slow; only for deep dives)

## Refresh procedure

When Hubitat ships new stable firmware, replace the whole set from a hub that
runs it, so a file the hub no longer serves does not stay behind:

```bash
cd resources/hub2-source && rm ./*.js
for f in appUI.js main.js helpers.js hub2utils.js hubitat.min.js success-compiled.js vue-hub2.min.js; do
  curl -sSf "http://<hub-ip>/ui2/js/$f" -o "$f" || echo "MISSING $f"
done
# every chunk the shell's filename map names
grep -o '"js/vue-hub2-"+({[^}]*}' vue-hub2.min.js | grep -o '"[a-z0-9-]*"' | tr -d '"' | while read -r n; do
  curl -sSf "http://<hub-ip>/ui2/js/vue-hub2-$n.min.js" -o "vue-hub2-$n.min.js" || echo "MISSING vue-hub2-$n.min.js"
done
# the hub's own Google Maps browser key does not belong in this repo
sed -i -E 's/AIza[0-9A-Za-z_-]{35}/GOOGLE_API_KEY_REDACTED/g' ./*.js
```

Then:

- Check that nothing is missing: a `MISSING` line, or a count of
  `vue-hub2-*.min.js` files that differs from the map's names plus the numbered
  chunks kept.
- The shell loads a few chunks by number (`grep -o '\.e([0-9]*)' ./*.js | sort -u`
  lists every id; the ones the map does not name are `vue-hub2-<id>.min.js`).
  Fetch each and keep the ones that hold a hub path (`grep -o 'fetch("/[a-z]'`).
- Record the platform version, capture date and hashes in *Capture state*, and
  update the sizes and the chunk count in the table.
- `vrb2-authoring-guide.md` is not a script: re-read it from the hub's MCP
  resource `hubitat://vrb2/schema` and update the date in its header.
- `git grep -n 'hub2-source\|vue-hub2\|appUI.js'` outside this folder and fix any
  comment whose file or anchor string moved. The watchdog sources are the
  exception: they change only for a CI or repair need
  (`docs/agents/github-workflow.md`).
- For each path in *Endpoints discovered* that no vendored script holds any more,
  say so in its row; a path a tool calls is checked on a hub first. A page can
  build a path from a template, so search for its distinctive part
  (`CloudController`), not the whole path.

## License note

These bundles are Hubitat's proprietary distributed code, included here under
the same terms as anyone accessing them from a Hubitat hub they own — as a
reference for interoperability with the published admin HTTP surface. Do not
redistribute outside this repo or the contexts that already legitimately serve
them.

## Pause/name wire observations (2026-09-07, platform 2.5.1.181)

Throwaway, device-free rules read through server 4.2.2 confirmed that RM's native
export state carries Boolean `paused`. This is distinct from the
`/app/ruleBuilderJson/<id>` response: the compiled-state health reader accepts
its `paused` field only when it is a Boolean. A newly created empty RM fixture
with no compiled/status pause evidence reported `paused:null`; after explicit
pause/resume, health reported true/false. Do not infer false from key absence.
Classic Visual Rule JSON carries `rulePaused`
and the rule's own `name` (including a user-typed `(Paused)` suffix); graph Visual
Rule JSON carries `rulePaused` and appends a real HTML span for its runtime pause
decoration. Remove only that graph decoration; preserve the own name as a string,
including a bare suffix, literal markup, and entity spellings. Pausing the classic fixture with a literal suffix
previously caused a false rename-verification failure despite the stored name
being correct. These are wire observations, not refreshed UI bundle captures.

Live BAT with PR #408 at `21370b18` additionally confirmed that **both builder JSON
`name` fields preserve the submitted string without HTML-encoding it**. A literal
`<span>(Paused)</span>` or `&amp;` survives verbatim in the raw response. Do not strip
tags or decode entities from either builder's own name. The app list appends the
pause span to a paused rule of either builder (see "Paused rules" above).

## App export and import, code source and trigger wire observations (2026-12-12, platform 2.5.3.149)

- An export file from the hub's Export/Import/Clone page holds every backslash of its JSON twice and the page's import
  halves them again, so a tab is written `\\t` and a quote inside a value `\\"`, which makes the file itself invalid
  JSON. Dropping one backslash from each escaped quote (a run of 4n+2 before it; a run of 4n ends the value) makes it
  parse and still import exactly. The server writes its exports in that form, so files move between the two.
- An installed child app has two methods of the hub's own, which the server uses instead of that page (read on platform
  2.5.3.161, 2026-12-25). Get the child with `getChildAppsByParentId`; its own type does not matter. A disabled child
  answers null to both, and a top-level app or the running app itself does not have them.
  - `exportAppData([<Long ids>])` returns plain JSON text `{deviceReplacements, appReplacements, appData}`, each keyed by
    id, or null for an app that does not exist. It exports exactly the ids it is given, so name the child apps too. A
    Dashboard child exports null.
  - `importAppData(<JSON text>)` creates the apps and returns `{newDeviceList, newAppList, newAppMap}` as text.
    `newAppMap` nests the ids: `{"<parent>": {"childIds": {"<copy>": {"grandchildIds": [...]}}}}`, or
    `{"<copy>": {"childIds": []}}` for a top-level app, whose child apps go in `childIds` in the shape above: only the
    export says whether the top id is the copy or its parent. `newAppList` holds the copy, its descendants and the
    parent, also when the parent was already there. An unknown app type answers null, and the reason ("App type not found for
    namespace: ... and name: ...") goes to the past logs of the app the method was called on. A copy
    goes under the installed top-level app of its parent's type, and the hub creates that parent when there is none. A
    top-level app the hub holds once and already has is left as it is. A child whose parent is itself a child app (a
    Button Rule) comes back under a new controller that belongs to nothing. A text that holds several separate apps
    creates all of them, each under its own parent, and so does one whose row gives `parentAppInstalledAppId` as a
    number: the hub finds a parent in the file only by its id as text.
  - Each `deviceReplacements` entry needs a numeric `useThisDeviceId`. Without it the hub creates a new virtual device.
  - The copy's name comes from the row's `appLabel` and the `origLabel` (Rule Machine) or `name` (Group, Scene) setting.
    A name the hub has yet to set, as for a Basic Rule before its first Done, stays unset.
  - `state.paused` survives the copy, with one status tag. A stopped rule's copy runs, and a disabled app's copy is enabled.
- `/hub2/appsList` `systemAppTypes[]` rows carry `id`, `name`, `namespace`, `menu`, `category`, `allowNewInstances`,
  `deprecated` and `description` (read on a C-7, platform 2.5.3.161, 2026-12-25). `allowNewInstances: false` marks the
  types Add Built-In App does not offer. An installed parent's own page names the child types it creates, as
  `app` elements with `namespace` and `appName` (Rule Machine `Rule-5.1`, Groups and Scenes several).
- `GET /installedapp/deleteState/<id>` empties an app's stored state, keeps its settings and answers
  `state deleted`. An unknown id also answers HTTP 200, with another text.
- Read on platform 2.5.3.161, 2026-12-29:
  - `GET /installedapp/statusJson/<id>` for an app that does not exist answers HTTP 404 with `{"userMessage": "This app
    could not be found. Refresh the Apps list and try again."}`.
  - A room's Occupancy Lighting config merges `triggerDevice`: `true` and `false` are stored, `null` removes the device,
    `{}` changes nothing. `selectedLightIds` is replaced whole. `appId`, `roomId`, `state` and an unknown key are ignored:
    the save answers `success:true`.
  - A form page gives every input without a description the text "Click to set", with nothing that marks it as a placeholder.
  - A text input stores what is posted as it is: tags, a bare `<` and `&lt;` are neither escaped nor stripped.
  - A Scene's label carries its status, `(On)`, `(Not Set)` or `(Not Captured)`, in a `span`; its `name` setting does not.
- App Cloner export: when the source app's label holds an apostrophe, the form refresh after
  `exportRuleButton` carries a `fileName` text input ("File name for download") instead of
  `filecontent`. Submitting `settings[fileName]` on page `main` returns the export. Rule Machine's
  status tags hold an apostrophe in their markup (`<span class='text-hubitat-danger'>(Paused)</span>`),
  so paused, stopped and Required Expression false rules all get this prompt.
- App Cloner instance: `GET /installedapp/sysAppApi/appCloner/app/<sourceId>` redirects to
  `/apps/api/<clonerId>/app/<sourceId>`. Following it stores the source id as `id` in the cloner's app state
  (`/installedapp/statusJson/<clonerId>`). The cloner is listed in `/hub2/appsList` as "Export/Import/Clone" with
  `hidden: true` and is not shown on the Apps page.
- App Cloner copies: without `settings[newName<id>]` a copy keeps the source's label text, status tag included.
  Rule Machine adds nothing, so the copied tag is stale: a clone of a stopped rule runs (`stopped: false`) yet
  still reads `<name> (Stopped)`. Rule Machine keeps the plain name in its `origLabel` setting, which the
  source's configure/json `settings` and the export's `appData.<id>.appSettings` both carry, which is
  where to read the copy's name. `state.paused` survives the copy. `state.stopped` does not: the copy runs.
- App Cloner import, as its app status shows it (2026-12-27, platform 2.5.3.161): `importNow: true` from the button click
  until the next render of page `importRule`, which does the import. After a success, `imported: true` and `importedAppIds`:
  the existing parent, the new app and its children, `[40, 1129]` for a rule, `[304, 1134, 1135]` for a Button
  Controller with one Button Rule. The order is not fixed: another import listed the Button Rule before its controller.
  The hub places the copy by the app type in the export, not under the parent of the app the cloner was opened for, so a
  controller imported through a rule lands under Button Controllers. Do not use `importedAppId`: for a copy whose shown
  label differs from the name asked for it was the parent (40, Rule Machine, for a paused rule). Before an import, and
  after a rejected one, these keys are absent.
- App Cloner rejection: the reason is a paragraph in the `body` of the reply to the form refresh after the click ("Error
  importing: ... App type not found for namespace: hubitat and name: ..."). The next read of the page no longer has it.
- App Cloner export is handed out once: the first read of page `main` after the Export click, by any client, has the
  `ruledownload` input with `filecontent`, and the next one has the Export button again. Another click brings the export
  back; a refresh does not. The `fileName` prompt stays until it is answered.
- App Cloner on a Button Rule: page `main` has no Export or Clone button. Its section title says "'...' cannot be Exported
  or Cloned" and a paragraph "Use parent app to Export or Clone Button Rules". A posted `cloneRuleButton` click still
  copies the rule, under a new Button Controller that has no parent, and so does an import of its export.
- App Cloner on a parent app (Rule Machine, Button Controllers): page `main` has the enum pickers `exportRule` and
  `cloneRule` for its child apps in place of the buttons. A posted `exportRuleButton` click answers an empty export.
- `GET /installedapp/createchild/hubitat/Button Rule-5.1/parent/<Button Controllers id>` answers 404: a Button Rule is made
  from its Button Controller's own page.
- `/app/ajax/code` and `/driver/ajax/code` answer `status:"success"` with an empty `source` for built-in code.
  An app ID that does not exist (`99999`, `0`, `abc`) answers the same with `id:null`; a driver ID that does
  not exist answers HTTP 500. No read answers an empty body or `status:"error"`.
- Rule Machine registers no subscription or scheduled job for some triggers: Local or Cloud End Point,
  Private Boolean, "Rule paused", and a trigger listed in `state.disabledTriggers`. A write therefore relies on
  Rule Machine's own verdict (`broken()` false; installed after a create), not on a subscription count.
- A Local or Cloud End Point trigger stores only `tCapab<N>`. The caller picks the verb by adding it to the URL
  after `/trigger`, before `?access_token=`: `/runRuleAct=<id>&<id>`, `/stopRuleAct=…`, `/getRuleList`,
  `/setHubVariable=<name>:<value>`, `/setHubVariableEncoded=…`, or a bare string that sets `%value%`
  (Hubitat's Rule Machine docs, "Using Rule Machine from HTTP requests").
