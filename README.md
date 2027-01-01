# cedar-cee-mcp

[CEDAR](https://metadatacenter.org/) — the Center for Expanded Data Annotation and Retrieval —
builds tools for authoring and applying metadata templates over scientific datasets. A CEDAR
**template** encodes a community's metadata standard in machine-actionable form — its fields,
their value types, and the controlled vocabularies they draw from — and an **instance** is a
template populated with values describing an actual dataset. Rich, standards-conformant metadata
is what makes scientific data findable and reusable; templates are how a community says precisely
what "conformant" means.

People, though, don't read JSON Schema — they meet a metadata standard as a **form**. CEDAR's
answer is the
[CEDAR Embeddable Editor](https://github.com/metadatacenter/cedar-embeddable-editor) (CEE;
[O'Connor et al. 2026](https://doi.org/10.5334/dsj-2026-002)), a web component that turns any
CEDAR template into a structured metadata-entry form — typed fields, required-value enforcement,
ontology-backed autocomplete via BioPortal, resolution of persistent identifiers such as ORCIDs
and RORs — and emits semantically rich JSON-LD.

The CEE's motivating idea is that metadata authoring should be **embedded in the environments
where people already work**, not delegated to a separate portal. Data platforms such as the Open
Science Framework and Dryad embed it at the point of dataset submission; consortia such as HuBMAP
and RADx use its read-only mode as the authoritative way to inspect their templates and instances.
Because forms are rendered from the template at runtime, an evolving community standard is
reflected in every embedding with no interface code to rewrite — and across these deployments,
putting structured authoring where the work happens has meant more complete, consistent, and
semantically valid metadata.

This is a [Model Context Protocol](https://modelcontextprotocol.io/) server that makes the LLM
conversation one more environment the CEE is embedded in. Metadata work increasingly starts in
such conversations — an LLM can draft a template, find the right ontology terms, assemble and
validate instances — but a chat transcript is a poor place to *inspect* a structured artifact, and
a worse place to *type in* twenty field values. The tools here let the LLM hand the screen over
at exactly those moments: display a template or a populated instance in the user's browser
for review (read-only, the same mode HuBMAP and RADx rely on), or open an editable form so the
user enters values directly — picking ontology terms from autocomplete rather than dictating them
through chat — with the completed instance flowing back into the conversation for whatever comes
next.

The `cedar-cee-mcp` is one of four MCP servers that together cover an end-to-end CEDAR-based
metadata pipeline:
[`cedar-artifact-mcp`](https://github.com/metadatacenter/cedar-artifact-mcp) **authors** templates
and instances, [`bioportal-term-mcp`](https://github.com/metadatacenter/bioportal-term-mcp)
supplies the **ontology terms** they bind to,
[`cedar-artifact-rest-mcp`](https://github.com/metadatacenter/cedar-artifact-rest-mcp) **persists** them to a CEDAR
server — and this one is where a person **sees and completes** them.

Everything runs on your own machine. The display and fill tools serve a private page from the
MCP server itself and open it in your browser (mechanics in
[How it works](#how-it-works) below). See [DESIGN.md](./DESIGN.md) for the principles and
the [CEDAR MCP Servers Roadmap](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-ROADMAP.md) for deferred work.

Templates with bound value constraints require model 1.7. The bundled editor accepts model
1.7, enforces the effective `_valueConstraints` rules snapshot, and keeps `_valueConstraintRef`
intact. Fetch the stored template with `get_template` and `format: json`. A YAML reference lacks the
effective rules. The session refuses that input, an inexact revision, a missing snapshot
or an older model marker on a bound field or its ancestors.

## Example workflow

Natural-language prompts the user gives the LLM, and what happens. Compact YAML is the primary
input form: this server converts it to the CEDAR JSON the CEE consumes through
`cedar-artifact-library` (DESIGN.md, Principle 5). CEDAR JSON is also accepted and passes through
untouched.

Assume the LLM has authored a Patient Study template with `cedar-artifact-mcp`:

```yaml
type: template
name: Patient Study
id: https://repo.metadatacenter.org/templates/7f1c9e4a-5b2d-4e8f-a3c6-9d0b2f5a8c1e
children:
  - key: Patient Name
    type: text-field
    name: Patient Name
  - key: Age
    type: numeric-field
    name: Age
    datatype: xsd:int
```

That YAML is what gets passed to the tools below, as it is — no export step. (Its JSON form, from
`render_schema_artifact` with `format: json`, works equally.)

*Show me this template.*

`show_template` opens a browser tab rendering the template as a **read-only** form — structure,
fields, and constraints, inputs disabled. The tool returns the URL (shown to the user in case the
tab didn't open); nothing is collected back.

*Let me fill in an instance of this template.*

`fill_instance` opens an **editable** form and waits. The user types values — controlled-term
fields autocomplete against BioPortal via the CEDAR terminology service — and presses the form's
**Done** button. The tool call returns with the populated instance as **JSON-LD, exactly as the
editor produced it**. Rendered as compact YAML by `cedar-artifact-mcp`'s
`render_instance_artifact` with `format: yaml`, the instance reads:

```yaml
type: instance
name: Patient Study metadata
id: https://repo.metadatacenter.org/template-instances/4b8e2d7f-9a1c-4f5b-b6e3-2c7a0d9f4e8b
isBasedOn: https://repo.metadatacenter.org/templates/7f1c9e4a-5b2d-4e8f-a3c6-9d0b2f5a8c1e
children:
  Patient Name:
    value: Alice
  Age:
    datatype: xsd:int
    value: 30
```

If the user is still filling the form when the wait elapses, the call simply returns control with
the session id — the form stays open indefinitely and nothing the user typed is lost.

*OK, I've finished the form.*

`collect_instance`, given the session id from `fill_instance`, fetches what the user submitted —
the non-blocking half of the fill story. If the user has not pressed Done yet, it says so rather
than failing; if the user pressed Done more than once (say, to fix a mistake they spotted), the
latest submission wins.

An instance names the template it is based on, so a form opened from a template without an `id`,
as one that has never been saved is, cannot return an instance. When the user presses Done,
`fill_instance` and `collect_instance` answer with an error that says why, and the page shows the
same reason. Save the template, then open the form with the saved one.

*Show me the populated instance.*

`show_instance` renders the instance read-only against its template — the full form with the
entered values in place.

*What forms do I have open right now?*

`list_sessions` reports every session this server has opened — id, mode, page URL, age, and, for
fill sessions, whether the user has submitted yet:

```
f3f61a88-0f8a-4ad4-a846-9f9ef493b805  VIEW_TEMPLATE  http://127.0.0.1:52144/s/f3f61a88-0f8a-4ad4-a846-9f9ef493b805  age=212s
ba242ba9-1c3b-4491-950c-c8d7f4291e04  FILL  http://127.0.0.1:52144/s/ba242ba9-1c3b-4491-950c-c8d7f4291e04  age=64s  submitted=true
```

## Tools

| Tool | What it does |
|---|---|
| `show_template(template, language?)` | Presents a read-only rendering of a template, so a person can review the metadata standard as the form it will become. Structure, fields, and constraints render exactly as they would for data entry, with inputs disabled. Nothing is collected back; the tool returns the page URL. |
| `show_instance(template, instance, language?)` | Presents a read-only rendering of a populated instance against its template. The full template structure shows, with unpopulated fields blank. |
| `fill_instance(template, instance?, timeout_seconds?, language?)` | Presents an editable form for populating an instance of the template. Waits up to `timeout_seconds` (default 120) for the user to press **Done** and returns the populated instance (JSON-LD, exactly as the editor produced it). If the user is still working, the call returns control to the conversation — the form stays open indefinitely, and `collect_instance` retrieves the result whenever the user finishes. Nothing expires. |
| `collect_instance(session_id)` | Fetches the submitted instance after the fact — the non-blocking half of fill. Latest Done press wins. |
| `list_sessions()` | What is currently showing: id, mode, URL, age, submitted state. |
| `ping(message)` | Echoes the message and reports the running MCP build, embedded CEE version and JavaScript SHA-256. |

The `template` and `instance` arguments accept compact or full YAML, or CEDAR JSON,
the JSON Schema and JSON-LD forms the CEE natively consumes. YAML is converted to CEDAR JSON
through `cedar-artifact-library` before it reaches the editor; JSON passes through byte-for-byte.
For a returned instance in compact YAML, convert with `cedar-artifact-mcp`'s
`render_instance_artifact` and `format: yaml`.

The bundled editor (2.0.52) can fill Boolean and Duration fields.

For `show_instance` and `fill_instance` you can pass sparse YAML alongside the template.
The MCP restores omitted fields and template property mappings before passing JSON-LD to the editor.
Keep cleared Boolean answers as `{datatype: xsd:boolean, value: null}` and preserve a named
attribute's `propertyIri` even when the attribute has no answer. When supplying JSON-LD
directly, pass a complete instance.

For individual choices in a YAML template use `type: term`. A local choice needs only its
`termIri` and `termLabel`. A choice from a vocabulary also has a `vocabulary` mapping with
`acronym` and `system`, and the mapping's `version` pins a release. Temporal fields use `fractional-second` for subsecond precision and
`timezoneEnabled` for the timezone setting.

The optional `language` argument sets the editor's UI language as an ISO code (for example,
`"de"`); untranslated strings fall back to English.

## How it works

An MCP server is a headless process — it has no screen of its own. To show a form, this server
runs a tiny web server on your machine (bound to `127.0.0.1` on a random port) serving one static
page per session. That page loads the CEE web component from this same server (pinned version,
served out of the jar), renders
the session's template or instance, and — in editable mode — sends what the user entered back to
the server when they press **Done**, where the waiting `fill_instance` (or a later
`collect_instance`) picks it up. Controlled-term autocomplete talks to CEDAR's public terminology
service directly from the browser. Sessions live in memory, are addressed by unguessable ids, and
die with the server. This is deliberately local, single-user machinery, not a deployable service
(DESIGN.md, Principle 2).

## Configuration

There is nothing to configure. Registration for Claude Code (`~/.claude.json`):

```json
"cedar-cee": {
  "command": "/usr/bin/java",
  "args": ["-jar", "/path/to/cedar-cee-mcp/target/cedar-cee-mcp.jar"]
}
```

Use the absolute path to `java`, and restart the client after editing its configuration. The
[MCP servers runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-RUNBOOK.md#configure)
covers registration for all four CEDAR servers.

### Check the running editor

In the connected client, call this server's `ping` tool with `{"message":"check editor"}`.
The version in parentheses belongs to `cedar-cee-mcp`. Compare the following CEE version and
SHA-256 of `cedar-embeddable-editor.js` with `cee.version` and `cee.sha256` in the intended
[pom.xml](./pom.xml). The first ping verifies the bundled bytes and caches the result.
It opens no browser, starts no HTTP listener and makes no network requests.

Replacing the jar leaves an existing JVM running the old build. Finish any open sessions,
restart the client or stop the server so the client respawns it, then ping again. If the CEE details are absent,
different or marked `CEE identity unavailable`, check the configured jar path and rebuild with
`./mvnw verify` if needed.

## Requirements

- Java 21+ and Maven 3.9+. The shared `cedar.version` selects the artifact library.
  Standalone builds resolve snapshots and releases from BMIR Nexus. In the CEDAR
  workspace, `cedarcli build java` uses the library built from the local sources.
- A browser. The CEE bundle is served locally, so the only network the form needs is CEDAR's
  terminology service for controlled-term autocomplete and its bridge service for the
  external-authority fields (ORCID, ROR, DOI, PubMed, RRID, NIH grant, PFAS).
- The build fetches the stable CEE package from npmjs once per pinned version; reads are
  anonymous, and a rebuild afterwards needs no network.

## Build

```bash
mvn package        # builds the shaded jar and its stable target/cedar-cee-mcp.jar copy
mvn test           # unit tests — in-process, no browser
mvn verify         # + the end-to-end IT: spawns the shaded jar, speaks real JSON-RPC over
                   #   stdio, and exercises the session web server over HTTP. No browser opens —
                   #   the subprocess gets a PATH containing only no-op open/xdg-open shims.
```

The browser gate runs the packaged server in Chromium, Firefox and WebKit:

```bash
mvn verify
cd browser
npm ci
npx playwright install chromium firefox webkit
npm test
```

The default gate verifies a bound model 1.7 template end to end: the editor flags an invalid
answer, accepts a correction, and returns the collected JSON-LD intact while keeping the binding
snapshot unchanged. It also checks that the server refuses unsupported binding versions before
opening a session.

On Linux, install the browser system libraries once with
`npx playwright install-deps chromium firefox webkit`. CI runs both Maven verification and this
gate. `CEDAR_TEST_WORKERS` bounds browser parallelism. Defaults are twelve on local hosts with at
least sixteen logical cores, up to four on smaller hosts, and two in CI.
All workers share one JVM over real MCP JSON-RPC, with independent sessions and browser contexts.
No desktop browser opens, and no CEDAR deployment or external credentials are needed. A jar older
than its sources is refused. Results, server logs and failure traces are kept in `browser/reports/`.

The three-engine checks cover read-only templates and instances, editing and exact JSON-LD
collection, replacement submissions, retry after a refused submission, concurrent session
isolation, and recovery from bundle/session-data loading failures. Every case runs without retries.

## Smoke test

For a protocol check without a browser, run `java -jar target/cedar-cee-mcp.jar` in a terminal.
Paste this line and wait for the capabilities and server information.

```json
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"smoke","version":"0"}}}
```

Paste the following lines and keep stdin open until both replies arrive.

```jsonl
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/list"}
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"ping","arguments":{"message":"hello"}}}
```

Expect six tools and `pong: hello (cedar-cee-mcp <build>) CEE <version> SHA-256 <digest>`.
Press `Ctrl-C` to exit. This checks a fresh JVM. To check an existing client,
[ping it directly](#check-the-running-editor).

For a manual check through your MCP client, call `show_template` with any
template and confirm the form renders read-only in the opened tab; then `fill_instance`, type a
value, press **Done**, and confirm the instance comes back. This end-to-end loop — bundle load,
read-only rendering, editable rendering, a controlled term resolved against the terminology
service, Done → submit → returned instance — has been verified against CEE
`2.0.52`. Watch the browser console while you do: CEE reports a configuration
key it does not read, and that is how a stale key is found.

## License

BSD-2-Clause.
