# Tekton Pipelines: Viewer & Lint — Design

IntelliJ Platform plugin that visualizes Tekton pipelines from static YAML (including
kustomize overlays) and reports definition errors and best-practice violations as
native IDE inspections.

Status: M1 implemented (model, loader, index, graph view, structure view). M2 implemented: TKN-S001..S020, S028, S029 and S030 as five inspections (`analysis/Lint.kt`, `ide/lint/`), go-to-declaration. M6 implemented: StepActions (S021, step refs resolved like taskRefs, S001); Pipelines-in-Pipelines (S022, S023); custom tasks (S024); Triggers model, TaskRun model, S025–S027, B012; EventListener view (`analysis/TriggerGraph.kt`). M3 implemented: task sources (`sources/`, `ide/sources/`), cache, Add source / Ignore fixes, settings page. M4 (optional) not started. M5 implemented: TKN-B001..B011 and B013 (`analysis/BestPractices.kt`), one inspection per rule; B012 implemented with M6.

## 1. Goals and non-goals

### Goals

- Draw a `Pipeline` (and the `Pipeline` behind a `PipelineRun`) as a graph in an IDE tool
  window: tasks as nodes, dependencies as arrows, issue badges on nodes.
- Detect **static definition errors**: broken references, missing/unknown params and
  workspaces, bad result references, cycles, type mismatches, deprecated API usage.
- Detect **best-practice violations**: unpinned images, missing resource limits,
  privileged steps, secrets in plain params, etc.
- Show issues the IntelliJ way: highlighting in the editor, Problems view, *Inspect Code*,
  severities configurable via the inspection profile.
- **Read-only**: the plugin never modifies user files. No quick fixes, intentions, completion,
  rename or generated code. Visualization and linting only.
- Support **kustomize** by running the `kustomize` binary and mapping issues back to source files.
- Resolve external task references (Hub/Artifact Hub, git, bundles, cluster) the way other
  IntelliJ plugins treat unresolved dependencies: a warning, plus an action to register a
  **task source** (directory, git repo, hub, OCI registry) or ignore the ref. A registered source
  is stored globally or per project and from then on used for **all** references. None of this
  touches project files other than the plugin's settings.

### Non-goals (for now)

- Live cluster access, run history, logs, Tekton Results.
- Runtime/performance analysis.
- Any modification of user files (quick fixes, migrations, refactorings, completion,
  suppress-comment insertion). Navigation is the only interaction.
- Web-based rendering (JCEF, JS layout engines) or third-party graph libraries.
- Helm (planned later; the design keeps a seam for it — see §5.4).

## 2. Tech stack

| Concern | Choice |
|---|---|
| Language | Kotlin (coroutines for background work) |
| Platform | IntelliJ Platform **2025.1+** (`sinceBuild = 251`), all JetBrains IDEs with the YAML plugin |
| Build | Gradle + IntelliJ Platform Gradle Plugin 2.x |
| YAML | Bundled `org.jetbrains.plugins.yaml` (PSI, multi-document support) |
| Pipeline view | Custom-painted Swing `JComponent` with a small built-in layered layout; no libraries, no web stack |
| Kustomize | External `kustomize` or `kubectl kustomize` via `GeneralCommandLine` |
| Tests | JUnit 4 (`kotlin-test-junit`, matches the platform test framework) for model/analysis; `BasePlatformTestCase` for IDE layer |
| Distribution | JetBrains Marketplace: signed builds, Plugin Verifier in CI against supported IDE versions |
| License | Apache-2.0 (`LICENSE` at repo root) |

No hard dependency on the JetBrains Kubernetes plugin; if present, coexist (do not register
conflicting JSON schemas for `tekton.dev`).

## 3. Architecture

```
┌──────────────────────────────── IDE layer (plugin) ────────────────────────────────┐
│  Inspections / ExternalAnnotator   Tool window (graph)                Ref actions  │
│  Settings (app + project)          Gutter "Show graph" marker         Indexes      │
└───────────────▲──────────────────────────────▲──────────────────────────▲──────────┘
                │                              │                          │
┌───────────────┴──────────┐   ┌───────────────┴───────────┐   ┌──────────┴──────────┐
│ Loaders                  │   │ Analysis                  │   │ Resolution          │
│  - PSI → model           │   │  - Graph builder          │   │  - Local index      │
│  - Renderer (kustomize)  │──▶│  - Rule engine + rules    │◀──│  - Task sources     │
│  - Source mapping        │   │  - Variable ($(...)) parser│  │  - Cache            │
└──────────────────────────┘   └───────────────────────────┘   └─────────────────────┘
                │                              │
                └──────────────┬───────────────┘
                       ┌───────┴────────┐
                       │     model      │  (plain Kotlin data classes)
                       └────────────────┘
```

Single Gradle module (IDE-only; no CLI planned). Packages:

- `model`, `analysis` — data model, `$(...)` parser, graph builder, rule engine, rules. Kept free
  of PSI by convention so rules can be unit-tested on hand-built models, but no strict
  isolation is enforced.
- `loader`, `kustomize`, `resolve` — PSI loader, kustomize renderer + source mapping, task
  sources and cache.
- `ide` — inspections, tool window, settings, actions.

### 3.1 Why a separate model instead of working on PSI directly

Rules need a cross-file view (Pipeline → Task in another file, kustomize-rendered output with
no PSI at all). The model carries a `SourceRef` per node so the IDE layer can map any finding
back to PSI, regardless of whether the model came from PSI or from rendered output.

## 4. Data model

```kotlin
data class SourceRef(val file: String, val startOffset: Int, val endOffset: Int,
                     val origin: Origin = Origin.Direct)   // Origin.Kustomize(...) for rendered

sealed interface TektonResource {
    val apiVersion: String; val kind: String; val name: String
    val namespace: String?; val source: SourceRef
}

data class Task(/* params, workspaces, results, steps, stepTemplate, sidecars, volumes */) : TektonResource
data class StepAction(/* params, results, texts, keys */) : TektonResource
// Steps may reference a StepAction via `ref:` (resolved like taskRef, kind StepAction; a resolver
// ref without a `kind` param gets `kind: stepaction` added, so sources look for a StepAction)
data class Pipeline(
    val params: List<ParamSpec>, val workspaces: List<WorkspaceDecl>,
    val results: List<PipelineResult>,
    val tasks: List<PipelineTask>, val finally: List<PipelineTask>, ...
) : TektonResource
data class PipelineRun(val pipelineRef: Ref?, val pipelineSpec: Pipeline?, val params: List<ParamValue>,
                       val workspaces: List<WorkspaceBinding>, val timeouts: Timeouts?, ...) : TektonResource
data class TaskRun(val taskRef: Ref?, val taskSpec: Task?, val params: List<ParamValue>,
                   val workspaces: List<WorkspaceBinding>, ...) : TektonResource

// Triggers (triggers.tekton.dev)
data class TriggerTemplate(val params: List<ParamSpec>, val templates: List<ResourceTemplate /* apiVersion, kind, resource? */>,
                           val texts: List<Text>, ...) : TektonResource
data class TriggerBinding(val params: List<ParamValue>, ...) : TektonResource      // kind TriggerBinding or ClusterTriggerBinding
data class TriggerSpec(val name: String?, val bindings: List<BindingEntry /* ref+kind or name/value */>,
                       val template: TemplateEntry? /* ref or inline spec */, val interceptors: List<Interceptor>,
                       val triggerRef: Ref.Local? /* EventListener entries only */)
data class Trigger(val spec: TriggerSpec, val labels: Map<String, String>, ...) : TektonResource
data class EventListener(val triggers: List<TriggerSpec>, val groups: List<TriggerGroup /* interceptors, matchLabels */>,
                         val matchLabels: Map<String, String>?, ...) : TektonResource
// Bindings and interceptors carry a canonical text (keys sorted) for TKN-B012.

data class PipelineTask(
    val name: String,
    val target: TaskTarget,                                      // see below
    val params: List<ParamValue>, val workspaces: List<WorkspaceBinding>,
    val runAfter: List<String>, val whenExprs: List<WhenExpr>,
    val matrix: Matrix?, val retries: Int?, val timeout: String?, val source: SourceRef
)

sealed interface TaskTarget {
    data class TaskByRef(val ref: Ref) : TaskTarget
    data class InlineTask(val spec: Task) : TaskTarget
    data class PipelineByRef(val ref: Ref) : TaskTarget          // Pipelines-in-Pipelines
    data class InlinePipeline(val spec: Pipeline) : TaskTarget
    data class Custom(val apiVersion: String, val kind: String, val name: String?, val spec: Map<String, Any?>?) : TaskTarget
}

sealed interface Ref {
    data class Local(val name: String, val kind: String) : Ref          // name: + optional kind:
    data class Resolver(val resolver: String, val params: Map<String, ParamValue>) : Ref  // hub, git, bundles, cluster, http
}

data class ParamSpec(val name: String, val type: ParamType, val default: Value?, val properties: Map<String, ParamType>?)
enum class ParamType { STRING, ARRAY, OBJECT }
```

Every list element and every scalar of interest carries a `SourceRef` (omitted above for brevity).

**API versions.** `tekton.dev/v1` and `tekton.dev/v1beta1` are both parsed. The loader normalizes
v1beta1 into the v1-shaped model (e.g. step `resources` → `computeResources`, `taskRef.bundle` →
bundles resolver) and remembers the original version so TKN-S019 can flag it. `ClusterTask` is
loaded as a `Task` with a deprecation flag. Triggers: `triggers.tekton.dev/v1beta1`.

### 4.1 Variable expressions

`$(params.x)`, `$(params.x[*])`, `$(params.obj.key)`, `$(tasks.t.results.r)`,
`$(tasks.t.results.r[0])`, `$(workspaces.w.path)`, `$(context.pipelineRun.name)`,
`$(tasks.status)`, `$(tasks.t.status)`, `$(results.r.path)`, `$(steps.s.results.r)`,
`$(tt.params.x)` (TriggerTemplate), `$(body.x)` / `$(header.x)` / `$(extensions.x)` (TriggerBinding), ...

A small dedicated parser (not regex soup) extracts typed references with offsets inside the
scalar. Used by rules (undefined param, unknown result) and by the graph builder
(result references create implicit edges).

The parser also reports **near-miss references** with their offsets, for TKN-S028:
`$root.x`, `${root.x}`, `{root.x}`, `{{root.x}}` where `root` is a Tekton root (`params`,
`tasks`, `workspaces`, `context`, `results`, `steps`, `tt.params`); `$( params.x )` (spaces);
unclosed `$(params.x`; misspelled roots (`param`, `task`, `workspace`, edit distance ≤ 2); and
`$((params.x))` (shell arithmetic). The dotted path is what separates these from shell
variables, since shell names cannot contain a dot. Bare `$x` / `${x}` is reported only when `x`
is a declared param and the scalar is not a `script:`.

### 4.2 Graph

```kotlin
data class PipelineGraph(val nodes: List<Node>, val edges: List<Edge>)

sealed interface Node { val id: String }
data class TaskNode(override val id: String, val task: PipelineTask, val isFinally: Boolean,
                    val resolved: ResolvedTask?,
                    val inputs: List<Port>,      // task params (declared, or only passed ones if unresolved)
                    val outputs: List<Port>,     // task results
                    val workspaces: List<Port>) : Node
data class PipelineParamsNode(override val id: String, val outputs: List<Port>) : Node      // pipeline params
data class PipelineResultsNode(override val id: String, val inputs: List<Port>) : Node      // pipeline results
data class PipelineWorkspacesNode(override val id: String, val outputs: List<Port>) : Node  // pipeline workspaces

data class Port(val name: String, val type: ParamType?, val state: PortState,
                val literal: String?,            // literal / $(context.*) part of the value, for display
                val source: SourceRef?)
enum class PortState { BOUND, DEFAULTED, MISSING_REQUIRED, UNKNOWN, UNUSED, MATRIX }

data class Edge(val from: PortRef, val to: PortRef, val kind: EdgeKind, val expression: String?)
data class PortRef(val node: String, val port: String?)   // port = null → node header
enum class EdgeKind { RUN_AFTER, DATA, WHEN, PIPELINE_PARAM, PIPELINE_RESULT, WORKSPACE }
```

Edges are created per `$(...)` reference: a param value
`"$(params.registry)/$(tasks.build.results.tag)"` yields two edges into the same input port
(one `PIPELINE_PARAM`, one `DATA`), each carrying the full expression for the tooltip.
`RUN_AFTER` and `WHEN` edges connect node headers. Ordering for layering uses `RUN_AFTER`, `DATA`
and `WHEN` edges; the params/results/workspaces nodes are placed outside the layering
(far left / far right).

Used by rules (cycle detection, race checks, unused results) and drawn by the tool window (§8.1).
`stages(): List<List<Node>>` groups tasks by longest-path layer; this is the column assignment for
the drawing. Finally tasks form their own column after all stages (no explicit edges).

## 5. Loading

### 5.1 Recognizing Tekton files

A YAML document is Tekton if `apiVersion` starts with `tekton.dev/` or `triggers.tekton.dev/`. Multi-document files
supported. A `FileBasedIndex` (`TektonResourceIndex`) maps `(kind, name)` → file + document
offset across the project, so lookups don't scan the project.

### 5.2 PSI loader

Converts a `YAMLDocument` into the model, recording `SourceRef`s from PSI ranges.
Results cached per file with `CachedValuesManager` (dependency: the PSI file). The
project-wide model is a `CachedValue` depending on `PsiModificationTracker` + the index.

### 5.3 Kustomize renderer

Trigger: a directory containing `kustomization.yaml` / `kustomization.yml` / `Kustomization`
whose rendered output contains Tekton resources (or which the user marks as a Tekton root).

Execution:

1. Create a temp wrapper kustomization:
   ```yaml
   resources: [<absolute path to user dir>]
   buildMetadata: [originAnnotations]
   ```
   so rendered resources carry `config.kubernetes.io/origin` (source path + ref) without
   modifying user files. **To verify:** origin annotations behave as needed for nested
   overlays and for absolute-path resources; otherwise fall back to running on the user dir
   directly with `--load-restrictor LoadRestrictionsNone` and heuristic mapping only.
2. Run `kustomize build <wrapper>` (or `kubectl kustomize`) off the EDT with timeout
   (default 15 s) and cancellation via `ProgressIndicator`.
3. Parse output into the model with `Origin.Kustomize(originFile, resourceKind, originalName)`.
4. Cache keyed on a hash of all files under the kustomization's input set (approximation:
   files under the dir and its `resources`/`components` dirs; invalidate on VFS change).

Source mapping for a finding at JSON path *p* on rendered resource *R*:

1. If origin file exists, locate *R* there by kind + **pre-transform** name (namePrefix/Suffix
   strip using the kustomization's settings) and resolve *p* within it → highlight there.
2. Else if *p* is absent in the origin file, search patches (`patches`, `patchesStrategicMerge`,
   `patchesJson6902`) referenced by the kustomization chain for one that targets *R* and touches *p*.
3. Else attach the finding to the `kustomization.yaml` (line of the resource entry) with the
   rendered path in the message.

Additionally: action *Show Rendered Output* opens a read-only `LightVirtualFile` of the
rendered YAML with exact highlighting.

Failure handling: missing binary → one notification with *Configure path…* / *Disable
kustomize rendering*; build error → error annotation on `kustomization.yaml` with stderr.

IntelliJ integration: `ExternalAnnotator` on `kustomization.yaml` and on files that are part of
a kustomize root — it runs out-of-band and is the standard way to surface results of external
tools.

### 5.4 Renderer seam (Helm later)

```kotlin
interface ManifestRenderer {
    fun detects(dir: VirtualFile): Boolean
    fun render(dir: VirtualFile, indicator: ProgressIndicator): RenderResult  // resources + origin info + errors
}
```

`KustomizeRenderer` is the first implementation; a `HelmRenderer` (`helm template`) plugs in
later with its own (weaker) source mapping.

## 6. Reference resolution

### 6.1 Task sources

A **task source** is a configured place where Task/Pipeline/StepAction definitions live. Once a
source is registered it is persisted and used for every reference in every Pipeline, with no
further per-reference action.

| Source type | Config | How it is used |
|---|---|---|
| Local directory | path | Scanned recursively (background, a cheap text scan for `kind` + `metadata.name`; dot-folders and `node_modules` skipped) for Tekton resources. Serves plain `name:` refs and, by name (and hub version), `resolver: hub`, `bundles` and `cluster` refs. |
| Git repository | URL or URL prefix, optional default revision | Serves `resolver: git` refs whose `url` (or `serverURL`/`org`/`repo`) starts with the location. The one file the ref names is fetched over HTTPS as a raw file (GitHub `raw.githubusercontent.com`, GitLab `/-/raw/`, Gitea/Forgejo/Bitbucket `/raw/`); no clone, no git binary. Does not serve `name:` refs: use a directory source on a clone for that. |
| Hub | endpoint (default `https://artifacthub.io`), type `artifact` (default) or `tekton` | Serves `resolver: hub` refs of the same type, with the resolver's defaults (`tekton-catalog-tasks` / `-pipelines` catalogs, `x.y` → `x.y.0` on Artifact Hub). |
| OCI registry | registry host (+ optional repo prefix) | Serves `resolver: bundles` refs whose image matches. Manifest (or the first of an index) → layer annotated `dev.tekton.image.kind`/`name` → tar or raw (JSON) content. Anonymous, Bearer-token handshake, or `auths` from the docker config file (no credential helpers). |
| URL prefix | URL prefix | Serves `resolver: http` refs whose `url` starts with the prefix; the file is fetched with a plain GET. An http ref names any URL, so it is only fetched when the user has allowed that prefix: opening a file must not make the IDE contact hosts the file chooses. |

**Scope.** Each source is stored either:
- **Global** (application level, applies to all projects), or
- **Project** (`.idea/tekton-viewer.xml`, can be committed so the team shares it).

Ignore patterns have the same two scopes.

**Network behaviour.** Once a remote source is registered, fetching for refs that match it is
automatic (background `Task.Backgroundable`, results cached). The plugin never contacts a host
that is not a registered source. Global kill switch "Offline mode" in application settings.
Respects IDE proxy settings. Git and hub fetches are anonymous (public repositories only for
now). Bundles: anonymous or docker config auth.

**Cache.** `PathManager.getSystemPath()/tekton-viewer/cache/<hash of the ref>/<name>.yaml`,
shared across projects, outside the project tree. Immutable targets (git commit SHA, versioned
hub task, bundle by digest) are cached permanently; mutable ones (branch, tag, `latest`) are
used at once and refetched once per IDE session, and again via the graph's Refresh button.
Failures are remembered until Refresh. Settings changes rescan and re-resolve.

### 6.2 Resolution order

For a `taskRef` / `pipelineRef` / StepAction `ref`:

1. **Inline** `taskSpec` / `pipelineSpec`.
2. **Project index** (§5.1), matching kind + name. Namespaces are not compared: a cluster
   decides those at apply time. A `taskRef` without `kind` means `Task` (never `ClusterTask`).
   A `taskRef` with both `apiVersion` and `kind` is a custom task (CustomRun) and is not
   resolved, even `tekton.dev/v1` + `Task`, as in Tekton's `TaskRef.IsCustomTask`.
3. **Kustomize-rendered resources** of the same root.
4. **Project sources**, in configured order.
5. **Global sources**, in configured order.

First match wins. Directory sources pick among same-named copies by version as below. The graph
tooltip lists the other sources that would also serve a resolved ref ("also in", shadowed):
directory sources whose index has the name and remote sources whose location matches. This never
fetches, so a matching remote source is listed even if it does not actually hold the file.

**Several resources with the same name in the project index** (e.g. Konflux keeps
`task/<name>/<version>/` copies side by side) are told apart by version:

- The ref's non-standard `version` field (Konflux: `version: "0.4"` or `version: current`) is
  matched against the resource's `app.kubernetes.io/version` label, or failing that a
  version-like folder in its path. An exact version picks that copy; `current`/`latest`/absent
  picks the highest. A version that no copy has leaves the ref **unresolved** ("version X not
  found in project") instead of guessing.
- Heuristics, applied before that: resources under a test-fixture folder (`golden`, `testdata`,
  `fixtures`) only match refs from inside that folder; a ref without a version prefers the copies
  sharing the most folders with the referencing file (`task/x/0.2/tests/p.yaml` →
  `task/x/0.2/x.yaml`).

**Pipelines-as-Code** (for runs in `.tekton/` or carrying PaC annotations), following PaC's
`pkg/resolve`: every Task and Pipeline in the `.tekton/` folder is inlined by name, plus the files
named in the `pipelinesascode.tekton.dev/task(-N)` and `.../pipeline` annotations of the run
and of the Pipeline it uses; annotated files win on a name clash. An annotation value is a repo
file only if it contains `/` (repository-root relative, so looked up from the run's folder
upwards); URLs and Hub names (`git-clone`, `foo.yaml`) are skipped. Tasks replace by-name refs
without a resolver (never `ClusterTask`); a by-name `pipelineRef` becomes a `pipelineSpec`. Both
become embedded specs, so propagated params and workspaces apply to them.

Unresolved → `ResolvedTask` absent; graph node drawn with a dashed border and "?" and rules needing
the target's spec (param/workspace matching) are skipped for that node instead of producing
noise. While a fetch is in flight the node shows a "resolving…" state and those rules are also
skipped.

### 6.3 Unresolved-reference inspection and actions

Reported as TKN-S001 by the references inspection: WARNING for resolver refs (no source serves
it, or fetching failed, with the reason), ERROR for plain local `name:` refs not found in the
project or in directory sources. Refs that are being fetched or scanned, or match an ignore
pattern, are not reported. Resolver refs a source does not serve but which the user never asked
about (no source at all and not ignored) are reported once as "no task source serves …".

Actions (Alt+Enter on the warning). They change only plugin settings, never the YAML:

- **Add task source…** — opens the source dialog **prefilled from the ref**: git URL from a
  `resolver: git` ref, hub endpoint for `resolver: hub`, registry from a bundle image, URL
  prefix (the ref's directory) for `resolver: http`, or a directory chooser for plain `name:` refs.
  The type is locked to the one that can serve the ref, with the reason under it: a ref without
  `resolver:` is looked up by name in the cluster (`pkg/reconciler/taskrun/resources/taskref.go:126-133`;
  only `Resolver != ""` goes to a remote resolver, line 91), so only a directory source serves it;
  `resolver: cluster` and unknown resolvers also get a directory. Settings → Task sources keeps
  the free type choice. User picks scope (Global / Project). On OK the
  source is saved, the ref resolves, and every other ref the source can serve resolves too.
  The plugin then follows that ref and reports once in a balloon what came of it: *Resolved* (with
  the file and a *Go to* link), or *Still cannot resolve* with the reason: the fetch error, not in
  the fetched content, or no source serves it (the new source does not match the ref's location).
- **Ignore…** — adds an ignore pattern (this exact ref, or e.g. all `resolver: cluster`) at
  Global or Project scope. It does not insert `# noinspection` comments. Patterns are globs
  (`*`) matched against `task/<name>`, `pipeline/<name>`, `clustertask/<name>`,
  `git/<pathInRepo>`, `hub/<name>`, `bundles/<name>`, `cluster/<name>`, `http/<url>`.

**Fetch and scan feedback.** Every background fetch batch and directory scan shows a *Fetching
Tekton refs* / *Scanning Tekton task source* balloon when it starts, replaced by the outcome when it
ends: each ref fetched (✓, or unchanged) or failed (✗ with the reason), or the number of resources
a directory holds. Successes are reported too, so it is always visible that something happened.
Failures are warnings with a link to the task sources settings. Rescanning a directory that was
already configured when the project opened, or was scanned before in this session (Refresh, a
settings change), reports only failures.

ClusterTask refs only get *Ignore*. The graph node shows the reason in its tooltip
(resolving…, ignored, no source, fetch error) and the file a resolved ref came from.

`resolver: cluster` has no matching source type; only a directory source containing a
same-named Task, or *Ignore*, applies.

Tekton Hub is deprecated; the hub resolver defaults to Artifact Hub (`type: artifact`), which is
also this plugin's default hub source.

## 7. Analysis rules

Each rule: stable ID, default severity, category, `check(ctx): List<Finding>`.
`Finding(ruleId, severity, message, sourceRef)`. In the IDE each structural category (§7.1) maps
to one `LocalInspectionTool`, and each best-practice rule (§7.2) has its own, so users can toggle
and re-level them in the inspection profile. Best-practice inspections always highlight at the
profile's level: many of them flag a team's deliberate choice (root containers, parallel writers,
params in internal scripts), and turning the one rule off, or down, in the shared profile
(`.idea/inspectionProfiles/`) is how a team records that choice. Inspections register no suppress
actions, and no quick fixes except the settings-only ones on unresolved refs (§6.3); the plugin
never edits YAML. `# noinspection` comments are not supported: the YAML plugin has no inspection
suppressor.

### 7.1 Static definition lint

| ID | Check | Default |
|---|---|---|
| TKN-S001 | `taskRef`/`pipelineRef`/StepAction ref unresolved (§6.3) | warn/error |
| TKN-S002 | Required task param (no default) not passed by PipelineTask | error |
| TKN-S003 | PipelineTask passes param the Task doesn't declare | warning |
| TKN-S004 | Param type mismatch (string ↔ array ↔ object); object keys missing after Tekton completes the passed value with the default's keys (error); object default lacking keys, admitted but a run passing nothing fails (warning); key outside the object param's `properties` (Tekton ignores it, warning). Declarations as Tekton's webhook checks them (errors): a `type` other than string/array/object, a default of another type than the declared one, a Task or StepAction object param without `properties`. In Task steps (also embedded Tasks, with the pipeline's or run's params in scope): an array param in `name`, `image`, `workingDir`, `script`, an env value or a volume mount, or not standing alone in a `command`/`args` item; a whole object param in a step field; an object key not in `properties` | error / warning |
| TKN-S005 | `$(params.x)` references undeclared param: error where Tekton's webhook checks (Task steps; pipeline task `params`, `matrix`, `when`; pipeline results), warning elsewhere (Tekton leaves it unreplaced) | error / warning |
| TKN-S006 | Task workspace (non-optional) not bound; binding to unknown pipeline workspace; binding a workspace the referenced Task does not declare (the TaskRun fails; a warning for a child Pipeline) | error |
| TKN-S007 | `$(tasks.t.results.r)`: unknown task, unknown result, a `finally` task referenced from `tasks` or from another `finally` task, or a task that runs a Pipeline (Pipelines-in-Pipelines results are rejected); `$(tasks.f.status)` of a `finally` task. In a step `script`: `$(results.r.path)` for a result the Task does not declare; `$(step.results.r.path)` for a result the step does not declare, when it declares any | error |
| TKN-S008 | `runAfter` names an unknown task or a `finally` task, or appears on a `finally` task at all | error |
| TKN-S009 | Cycle in `runAfter` ∪ result-ref edges | error |
| TKN-S010 | Duplicate PipelineTask names / param names / workspace names / step names; duplicate params and workspace bindings in a pipeline task, PipelineRun or TaskRun (error); duplicate results and TriggerTemplate params (warning: Tekton accepts them) | error / warning |
| TKN-S011 | Names not DNS-1123 compliant, step names included; resource names over 63 characters (Tekton's limit) (error). Param, object key and result names outside Tekton's format (warning, though Tekton rejects them) | error / warning |
| TKN-S012 | Both or neither of `taskRef`/`taskSpec` (pipeline task, TaskRun); of `pipelineRef`/`pipelineSpec` (PipelineRun) | error |
| TKN-S013 | Pipeline result value references nonexistent task result | error |
| TKN-S014 | Unused Pipeline param / workspace / Task result; key passed to an object param without `properties` that is never referenced | weak warning |
| TKN-S015 | PipelineRun: missing required pipeline params / workspaces, unknown pipeline. TaskRun with `taskRef`: binding a workspace the Task does not declare | error |
| TKN-S016 | `when` malformed: an `operator` other than `in`/`notin`, empty `values`, `cel` with `input`/`operator`/`values` (an empty `input` is allowed); `cel` alone gets a warning (needs the `enable-cel-in-whenexpression` feature flag, off by default); refs to unknown results | error / warning |
| TKN-S017 | Matrix param (`params` or `include`) also in `params`, or matrix on non-array param | error |
| TKN-S018 | `timeouts` as Tekton validates them: not a Go duration, negative; `tasks`/`finally` over the pipeline timeout (1h when unset) or `"0"` while the pipeline timeout is finite; `tasks + finally` over the pipeline timeout, also when it is `"0"` | error |
| TKN-S019 | Removed or old API: `ClusterTask` (removed from Tekton Pipelines, error), `resources:` (error in `tekton.dev/v1beta1`, which rejects it; warning in v1, which has no such field), `tekton.dev/v1beta1` (warning), `triggers.tekton.dev/v1alpha1` (weak warning: still served, v1beta1 is current) | error / warning / weak warning |
| TKN-S020 | `$(workspaces.w.path)` for undeclared workspace (Tekton never checks these, it leaves them unreplaced) | warning |
| TKN-S021 | StepActions (in *Params & workspaces*). A step with `ref:` also setting a field the StepAction defines (`image`, `command`, `args`, `script`, `workingDir`, `env`, `volumeMounts`, `results`); `params` on a step without `ref`; a required StepAction param not passed, or a param it does not declare (Tekton fails the run on both); a StepAction without `image`, with `script` and `command`, or using `$(params.x)` in its `script`. Param type mismatches are S004, undeclared `$(params.x)` in a StepAction S005, unresolved refs S001 | error |
| TKN-S022 | Pipelines-in-Pipelines: cycle across pipelines (A → B → A, through `pipelineRef`s and embedded `pipelineSpec`s), reported on the `pipelineRef`. A child Pipeline's params and workspaces get S002/S003/S004/S006 like a Task's; an embedded `pipelineSpec` is checked as a Pipeline that receives the parent's params and workspaces | error |
| TKN-S023 | Pipelines-in-Pipelines used (`pipelineRef`/`pipelineSpec` need `enable-api-fields: alpha`; the default, beta, rejects them) | warning |
| TKN-S024 | Custom task (`taskRef`/`taskSpec` with an `apiVersion`, or a kind other than Task, as Tekton classifies them): info that it runs as a CustomRun and its params and results are not checked; error for a missing `kind` or `apiVersion`, or an `apiVersion` not of the form group/version. Shown opaque (dashed) in the graph | error / info |
| TKN-S025 | TriggerTemplate: `$(tt.params.x)` in `resourcetemplates` for an undeclared param (Tekton's admission webhook rejects it); no `resourcetemplates`; a resource template without kind or apiVersion; a declared param that no resource template uses | error / weak warning |
| TKN-S026 | TriggerTemplate `resourcetemplates`: embedded PipelineRuns and TaskRuns get all rules above (no own findings). A name or `pipelineRef`/`taskRef` containing `$(...)` is filled in when the trigger fires, so S001/S011 skip it | — |
| TKN-S027 | Trigger and EventListener triggers: binding/template/`triggerRef` not in the project (error; a ClusterTriggerBinding is a warning, it may live in the cluster only); binding with both ref and name, bad binding kind, inline binding without value, template with both or neither of ref/spec; a param bound twice (Tekton fails the trigger); a binding provides a param the template doesn't declare (warning); a template param without default that no binding provides (warning: Triggers only logs it and leaves the reference unreplaced; skipped when a binding is unresolved) | error / warning |
| TKN-S028 | Malformed variable reference, Tekton won't substitute it: `$params.x`, `${params.x}`, `{params.x}`, `{{params.x}}`, `$( params.x )`, unclosed `$(params.x`, misspelled root (`$(param.x)`, "did you mean `params`?"). In pipeline task `params`, `when` and `matrix` any `$(...)` not starting with `params`, `tasks`, `finally`, `context`, `workspaces`, `results` or `tt.params` is an error, as Tekton's webhook rejects it (`$(HOME)`, `$(uid)`). Bare `$x` / `${x}` for a declared param outside `script:`, and `$((params.x))`, get a weak warning (§4.1) | error / warning / weak warning |
| TKN-S029 | Spec structure Tekton's webhook rejects: a Task without steps; a step without an image (unless the `stepTemplate` has one) or with both `script` and `command`; the same for sidecars; a Pipeline with `finally` but no `tasks`; an empty Pipeline spec | error |
| TKN-S030 | A by-name ref (Task, StepAction, Pipeline, TriggerBinding, TriggerTemplate, Trigger) that several project files define equally well (same version, same folder nearness, §6.2): the plugin picks one arbitrarily, so the graph, usages and lint may use a different copy than meant. In a cluster a name is unique per kind and namespace, so Tekton never chooses | warning |

### 7.2 Best practices

| ID | Check | Default |
|---|---|---|
| TKN-B001 | Step/sidecar/stepTemplate image without tag or with `:latest` (images built from `$(...)` skipped) | warning |
| TKN-B002 | Image not pinned by digest (opt-in, off by default) | weak warning |
| TKN-B003 | Missing `computeResources` (requests/limits) on step and no `stepTemplate` default | weak warning |
| TKN-B004 | `securityContext.privileged: true` or `allowPrivilegeEscalation: true` | warning |
| TKN-B005 | Param name ends in a secret word (`password`, `passwd`, `passphrase`, `token`, `apiKey`, `privateKey`, `accessKey`, `clientSecret`; not when its description mentions a Secret, which means it names one), or any value holds a recognisable credential (GitHub/GitLab/Slack tokens, AWS/Google keys, PEM private keys) — use a Secret workspace / env `secretKeyRef` | warning |
| TKN-B006 | Two tasks without ordering (runAfter / result refs, transitively) bind the same pipeline workspace, the task's declaration is not `readOnly`, no distinct `subPath`s, and their `when` guards do not exclude each other (`in` vs `notin` same values, or `in` disjoint values). Only resolved or embedded tasks count; matrix tasks skipped (possible race). Weak: tasks may write different folders of the workspace, which the plugin cannot see | weak warning |
| TKN-B007 | `script` with a shell shebang (`sh`, `bash`, …) and neither `-e` on the shebang nor `set -e` / `set -o errexit`, and more than one command. Scripts without a shebang are not reported: Tekton prepends `#!/bin/sh` + `set -e` to those | weak warning |
| TKN-B008 | Hardcoded `namespace:` in Task/Pipeline definition | weak warning |
| TKN-B009 | Missing `description` on Pipeline/Task/params | weak warning (off by default) |
| TKN-B010 | `$(params.x)` interpolated directly into `script` (injection risk) — pass via env. Weak: harmless when only trusted callers set params | weak warning |
| TKN-B011 | Large inline `taskSpec` (> 5 steps) — suggest extracting to Task | info |
| TKN-B012 | Duplicated trigger configuration within one EventListener (compared on the normalized model, key order ignored): identical inline `bindings` in several Triggers (→ shared TriggerBinding); identical `interceptors` (→ `triggerGroups`); TriggerTemplates differing in ≤ 2 scalar values (→ one template with params, message names the differences); PipelineRuns repeating the same `taskRunTemplate`, `timeouts`, `workspaces` bindings or ≥ 3 identical params (→ Pipeline param defaults or kustomize; Tekton has no PipelineRun sharing). Reported on each copy, pointing to the others. Interceptors compare in order, ignoring their display `name`; templates are compared once per distinct template (a template shared by two triggers is not a copy); near-identical templates need ≥ 3 scalars and suppress the PipelineRun-field check for that pair | weak warning |

| TKN-B013 | `runAsUser: 0` or `runAsNonRoot: false` (an absent `runAsNonRoot` is not reported: nearly every Task would be). Weak: some tasks need root | weak warning |

One inspection per rule, in *Tekton | Best practices*; B002 and B009 are off by default.

Rule set is extensible via an extension point (`tektonViewer.rule`) so teams can add rules
later without forking.

## 8. UI

### 8.1 Graph editor tabs

The graph opens in an editor tab, not a side tool window: pipelines are wide, and a tab gets the
full editor width and can be split next to the YAML or dragged out into its own window. One tab
per Pipeline or PipelineRun, so several graphs can be open side by side. The tab is named after the
pipeline; same-named pipelines in different folders get the differing folders appended
(`check · 0.2`), and the tooltip shows kind, name, the pipeline's `spec.displayName` (if any) and
file. A tab opens from the gutter icon on a
Pipeline/PipelineRun `kind:` line. A tab always shows its own
pipeline; it follows the caret only to select the nodes using the Task under it.

YAML files with a Pipeline or PipelineRun also open in a split editor, like Markdown: three
buttons switch between text, text + graph and graph. It opens text-only; the IDE remembers the
layout per file. The preview shows the pipeline under the caret, or the file's first one, so a
multi-document file switches graphs as the caret moves. Navigating to the YAML from graph-only
(double-click, *Go to ...*) switches to text-only, else the caret would move in the hidden text. Which files get it is decided by a quick
text check for a top-level `kind: Pipeline`/`PipelineRun` when the file opens (works while
indexing); a file that becomes a pipeline later gets it when reopened. The separate tabs remain
for a full-width graph or one dragged out into its own window.

A hidden graph (a background tab, a text-only split editor) does not rebuild on YAML or source
changes; it catches up when shown.

Node-editor style: every task is a box with **input ports** (its params) on the left and **output
ports** (its results) on the right. Data edges run from a result port to the param port that
consumes it, so the flow of values through the pipeline is visible.
A task with a `displayName` is titled with the name Tekton gives its TaskRun
(`childReferences[].displayName`), as far as it is known before the run (`DisplayNames`): pipeline
params replaced as `ApplyParameters` does (`apply.go` 89-129; run values as is, defaults resolved
recursively; a cycle or undefined reference fails the run, so nothing is replaced), but only when
the task is not matrixed (`replaceVariablesInPipelineTasks` 553-569); then `params.x` replaced with
the run's and the task's string params (`pipelinerunstate.go` `getDisplayName` 310-361). Context,
result, status and matrix refs stay, drawn as `$(…)` in the box since they can be long. The subtitle then starts with the task's name
(`fetch → git-clone`); edges and ids use the name. The info panel shows the name, the displayName
as written and the `matrix.include` names (one of which replaces the title per matching combination).
Execution-status refs in finally tasks (`$(tasks.t.status)`, `$(tasks.t.reason)`) draw a data edge
from task t's header; the aggregate `$(tasks.status)` draws one from every non-finally task.

```
┌ Tekton ─────────────────────────────────────────────────────────────────────────────────────────┐
│ Source: (•) files ( ) kustomize: prod                                          ✖ 1 ⚠ 1 ? 1        │
│ [⟳] [Fit] [−][+] [Collapse nodes]  Show: [✓ Pipeline params] [✓ Pipeline results]               │
│                                          [☐ Workspaces] [☐ Literal values]                      │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│ ┌ Pipeline params ┐   ┌ clone ─── git-clone ┐   ┌ build ─────── buildah ┐   ┌ Pipeline results ┐│
│ │        git-url ●├──▶●url          commit ●├──▶●IMAGE_TAG   IMAGE_DIGEST●├──▶●image-digest      ││
│ │       revision ●├──▶●revision        url ●│ ┌▶●IMAGE                     │   └──────────────────┘│
│ │       registry ●├─┐ └─────────────────────┘ │ ○DOCKERFILE  (default)     │                       │
│ └─────────────────┘ └────────────────────────┘ └───────────────────────────┘                       │
│                                                                                                   │
│   edges: ──▶ data (result/param → param)   ━━▶ runAfter, when (into the header)                  │
│   ports: ● bound   ○ defaulted   ◌ missing required (red)   ⊗ unknown (red)   ◐ unused result     │
└───────────────────────────────────────────────────────────────────────────────────────────────────┘
```

The `IMAGE` port above gets an edge from `registry` and from `clone.commit` when its value is
`"$(params.registry)/app:$(tasks.clone.results.commit)"` (one edge per reference; tooltip shows
the expression).

**View toggles** (toolbar). Initial defaults: *Pipeline params* and *Literal values* on; *Pipeline
results*, *Workspaces* and *Collapse nodes* off. Toggle state is stored per project (workspace
state): changing a toggle makes it the default for graph windows opened afterwards. Collapse is
never switched on automatically, whatever the pipeline size.
- *Pipeline params*: source node at the far left, one output port per pipeline param, showing its
  default (`= main`), what the PipelineRun passes (`← main`: it comes from outside, like a filled-in
  value), or `= (no default)`.
- *Pipeline results*: sink node at the far right, fed by `$(tasks.t.results.r)`.
- *Workspaces*: workspace ports in a separate section at the bottom of each node, fed from a
  *Pipeline workspaces* source node. Two writers on one workspace without ordering get the
  TKN-B006 badge on the edge.
- *Literal values*: input ports show their literal value inline (`= "main"`), truncated; workspace
  and context references in it are shortened to `$(…)`. A value with pipeline-param references shows with those params filled in and `←` instead
  of `=`, like a workspace binding (`IMAGE ← gcr.io/…`): it comes from outside the task. Filled in as
  Tekton does before the run (`ParamReplacements`: `ApplyParameters`, `apply.go` 89-129, then
  `ParamValue.ApplyReplacements`, `param_types.go` 563-618, which also expands whole-array and
  whole-object refs); what is left (results, context, status) is shortened to `$(…)`
  (`← docker.io/app:$(…)`). A value with only result refs shows nothing; the info panel shows the
  expression and the filled-in value. Task titles from `displayName` are substituted whatever this toggle says: the title is
  the name Tekton shows for the run.
- *Collapse nodes*: hide ports, show headers only; data edges are merged into one edge per node
  pair (label shows the count). For large pipelines and an overview.

**Ports:**
- Resolved task: all declared params (in declaration order), all declared results.
- Unresolved task: only the params actually passed; results only as far as downstream tasks
  reference them (shown in italics, "inferred").
- Custom task: only the params passed; no results.
- Matrix params: marked `[ ]` (fan-out).
- `when` expressions and pure `runAfter`: header-to-header edges (no ports).
- Node-to-node edges in every view (`runAfter` and `when` here, `EdgeKind.TRIGGER` in §8.4) share one
  style: solid, in the node border color (`Component.borderColor`) and as thick as the node borders
  (`Colors.STRUCTURE`). Param and result edges are a soft blue (`TektonGraph.dataEdge`, New UI
  palette Blue9 / Blue3; no platform key has this meaning), so they do not outweigh the structure;
  port dots and a selected port row keep the strong blue (`TektonGraph.data`). A selected node gets a thicker border
  in its own colour family: the text colour for a grey border, the same red or yellow for a problem border. A `when` edge is told apart by where it starts (a
  param or result port) and by the node's info text.
- Port state shows issues directly: missing required param, unknown param, unused result.

**Layout** (simple Sugiyama-style, all in-house):

1. *Layers*: longest-path layering from `RUN_AFTER` + `DATA` + `WHEN` edges (`stages()`); one
   column per layer, `finally` tasks in a separate, boxed column. Pipeline params node in a column
   before all layers, pipeline results node in a column after `finally`.
2. *Long edges*: an edge spanning more than one layer gets a virtual waypoint in each
   intermediate layer, so it is routed between nodes instead of through them.
3. *Ordering*: a few up/down sweeps of the barycenter heuristic over **port** positions (not node
   centers) to reduce crossings; ties broken by YAML order so the layout is deterministic and
   stable across edits. Input ports stay in declaration order; connected result ports and
   pipeline params follow the inputs they feed, and pipeline workspaces follow the task workspace
   rows they are bound to, so parallel edges between two nodes do not cross (`untangle`).
4. *Coordinates*: fixed column spacing; node width = widest label in its column; node height
   from its port count; nodes packed top-to-bottom per column. Edges drawn as cubic Béziers from
   port to port through their waypoints.

Good enough for typical pipelines (tens of tasks, a few params each). No incremental layout;
re-layout on change is cheap at this size.

**Nodes:** rounded rectangle; header with task name and `→ <task ref>`, then ports. Badge with worst severity
(`AllIcons.General.Error` / `Warning` / `Weak warning`). Unresolved ref: dashed border + "?".
Custom task: distinct border style and `custom: <kind>` line. Pipelines-in-Pipelines: node with a
"stack" marker; *Open Child Pipeline* in its context menu opens the child pipeline in its own
graph tab (a cycle is marked TKN-S022). Steps are not drawn (StepAction refs appear in
the node tooltip).

**Interaction:**
- Click node: select it, highlight its upstream/downstream paths, dim the rest (edges keep their width). Click again or
  on empty space to clear.
- Click port: **trace the value** (pinned) — highlight every edge and port the value comes from
  (back to pipeline params or literals) and everything it flows into; dim the rest. The info
  panel shows the value expression, *comes from*, *goes to* and the port's issues.
- Hover port: tooltip with the same information; no tracing on hover.
- Double-click port: navigate to the param/result in YAML (the PipelineTask param; for an output
  port, the Task's result declaration).
- Double-click node / Enter / F4: navigate to the PipelineTask in YAML. Context menu: *Go to Task
  definition*, *Open Child Pipeline* for Pipelines-in-Pipelines, and for unresolved nodes the §6.3 actions.
- Hover tooltip: task ref, params passed, workspaces bound, results consumed/produced, `when`
  expressions, and the list of issues on that task.
- Hover on edge: full value expression (e.g. `"$(params.registry)/app:$(tasks.clone.results.commit)"`)
  or the `when` expression.
- Ctrl+wheel zoom, drag empty space to pan (inside `JBScrollPane`), *Fit* button. Arrow keys move
  selection between nodes.
- Drag a node to move it. Moves are stored as per-node offsets on top of the automatic layout
  (`GraphLayout.moved`), per graph (file + resource) in workspace state, so they
  survive edits and view toggles; offsets of vanished nodes are ignored. Edges follow: an edge keeps
  its waypoints only while both ends moved together, else it runs straight between the ports. The
  finally band stretches to cover moved finally tasks. When the automatic layout has changed since a
  move, an offset can end above or left of the canvas; the whole graph then shifts right and down to fit,
  which keeps the arrangement. *Reset Layout* drops the offsets.
- Toolbar counters: pipeline-level issues (unused params etc.) that belong to no task; click jumps
  to the first one.
- Graph tabs exist for Pipelines, PipelineRuns and EventListeners; Triggers, TriggerTemplates and
  (Cluster)TriggerBindings open the EventListener view starting at themselves (§8.4). The caret in a Task selects the nodes using it.
  Graph tabs survive a restart: their files live in a read-only `tekton-graph://` file system whose
  URL holds the kind, name, YAML file URL and tab title, since the IDE reopens tabs by URL. A tab whose
  YAML file is gone is not reopened.
- Source toggle: plain files vs a selected kustomize root (rendered).

**One node model:** every box, in this view and the EventListener view (§8.4), is read through the
same `Node` properties: input/output/workspace ports, text lines, title, subtitle, marker colour,
dashed (unresolved, custom, synthetic), lint findings, placement. Layout, painter and info panel never
ask which kind a node is, so the kinds look and behave alike; only the builders differ. The badge is
the worst of: the lint findings in the node's YAML (by span, as in §8.4; for a task its PipelineTask
entry), ✖ for a required value not passed (Tekton rejects it), ▲ for a value passed but not
declared where it goes, or with no value that Tekton accepts. A port with no value at all shows
`= (no default)`, on any node.

**Rendering:** colors from `JBColor` / the editor color scheme so light and dark themes work;
`Graphics2D` with antialiasing; HiDPI via `JBUI.scale`. No issue list in the tool window: issues
live in node badges/tooltips, in the editor, and in the standard Problems view.

### 8.2 Editor integration

- Inspections highlight in editor and appear in Problems view / *Inspect Code*.
- Gutter icon on `kind: Pipeline` → *Show graph*.
- Ctrl+Click / Go to Declaration on `taskRef.name`, `runAfter` entries, `$(tasks.x.results.y)`,
  `$(params.x)` via a `GotoDeclarationHandler` (navigation only; deliberately not
  `PsiReference`, which would enable rename).
- No completion, no intentions, no JSON schema registration (it would add completion).

### 8.3 Structure view

Tekton-aware Structure tool window / File Structure popup (Alt+7 / Ctrl+F12) for YAML files
containing Tekton resources. Complements the graph: the graph shows flow, the structure view
shows contents.

```
pipeline.yaml
├─ ▣ Pipeline build-and-deploy
│  ├─ Params: git-url, revision, image
│  ├─ Workspaces: source, docker-config
│  ├─ Results: image-digest
│  ├─ Tasks
│  │  ├─ clone → git-clone
│  │  ├─ ✖ lint → golangci-lint
│  │  ├─ build → buildah
│  │  └─ ⚠ deploy → deploy-task
│  └─ Finally
│     └─ notify → send-to-slack
└─ ▣ Task deploy-task
   ├─ Params / Workspaces / Results
   └─ Steps: apply, verify (→ kubectl-apply StepAction)
```

- One root per Tekton document; non-Tekton documents in the same file show the plain YAML
  structure.
- Kinds: Task, StepAction, Pipeline, PipelineRun, TaskRun, TriggerTemplate (→ resourcetemplates),
  TriggerBinding, EventListener.
- Severity icon on elements that have issues (from the same findings as the inspections).
- Sorters: YAML order (default), alphabetical. Grouper for Pipeline tasks: *Group by stage*.
  Filters: hide params / workspaces / results.
- Navigation, autoscroll to/from source and speed search come free from the platform.
- Implementation: `StructureViewBuilderProvider` registered for the YAML file type
  (`com.intellij.structureViewBuilder`), returning `null` for non-Tekton files so the YAML
  plugin's own structure view is used there. **Verified:** the `structureViewBuilder` beans for
  key `YAML` are tried in order and a `null` result falls through to the language structure view,
  so registering with `order="first"` is enough.
- Built directly on the YAML PSI (same header checks as the loader, §4), so every element is the
  PSI node itself and navigation/autoscroll need no extra code. M1 ships the alphabetical sorter
  only; the stage grouper and the filters come later.

### 8.4 EventListener view

Answers "what does this event start?". Opens in its own graph tab (§8.1) from the gutter icon of
an EventListener, and as the graph half of the split editor of an EventListener file (as Pipeline
files, §8.1). The other trigger kinds open the same view from their gutter icon, starting at
themselves:

- Trigger: its own chain, bindings → template → runs → targets.
- TriggerTemplate: template → runs → targets. What feeds it is not known there, so its params keep
  their declared look: a default is shown, a param without one is not marked as missing a value.
- TriggerBinding / ClusterTriggerBinding: every Trigger resource and EventListener inline trigger
  that uses it (a binding entry without `kind` means TriggerBinding: tektoncd-triggers
  `pkg/apis/triggers/v1beta1/trigger_defaults.go:42-43`, `pkg/template/resource.go:85-93`), each
  with its whole chain, so the template params show what all bindings of that trigger give them.

Same painted-graph
component and layout code as §8.1. Header edges show which element uses which; param ports show
how an event's values travel (sketch shows headers only):

```
 EventListener ─┬─ Trigger build ── push-binding ─┐
  github-push   │   [github: only if …, cel: …]   ├─ build-template ── PipelineRun ── Pipeline build-and-deploy
                │                                 │
                └─ Trigger scan ─── push-binding ─┴─ scan-template ─── PipelineRun ── Pipeline security-scan
```

- Columns: EventListener → triggerGroups (if any) → Triggers → TriggerBindings → TriggerTemplates
  → PipelineRuns/TaskRuns in `resourcetemplates` → Pipelines/Tasks they reference.
- Triggers from `spec.triggers`, `triggerGroups` and `kind: Trigger` resources selected via
  `spec.resources`; inline and referenced bindings/templates both shown (a shared ref is one node
  with several incoming edges).
- A Trigger (and a triggerGroup) lists one line per interceptor, saying when it lets the event
  through (`Interceptors.line`, from the core interceptors' code in tektoncd-triggers `pkg/interceptors`):
  - cel: its `filter` (`cel/cel.go` 160-169);
  - github, gitlab, bitbucket: the `eventTypes` (checked against `X-Github-Event`, `X-Gitlab-Event`,
    `X-Event-Key`) and the secret a signature or token is checked with; github also its OWNERS check;
  - slack: the payload fields it requires;
  - any other interceptor (a custom or namespaced one, a webhook): "only if it accepts the event", since
    the sink stops on any response that does not say continue (`pkg/sink/sink.go` 421-425, 578-580).

  A core interceptor with nothing to check shows only its name. A Trigger's `serviceAccountName` adds
  "runs as …": the sink creates the resources with it (`sink.go` 450, 597-610). A long line is cut
  with "…" in the node; the info panel shows it whole.
- Param ports, data edges port to port, as Triggers and Pipelines pass values:
  - a Trigger has one out-port per event field its bindings read: `body.…`, `header.…`, `extensions.…`,
    `context.eventID`, the parts of the event (`pkg/template/event.go` 80-86), found as
    `findTektonExpressions` finds them, header names made canonical (`pkg/template/jsonpath.go` 174-209).
    Each feeds the binding params that read it. The `extensions` its own core interceptors add
    (CEL overlays, GitHub `changed_files`, Slack fields) get a port too, unused when no binding reads it;
  - a binding param is one row with a port on both sides, showing what it takes from the event
    (`= $(body.after)`);
  - a TriggerTemplate param is one row with a port on both sides. A binding param feeds the template
    param of the same name (`resolveBindingsToParams`, tektoncd-triggers `pkg/template/resource.go`
    75-114, merges all bindings' params; `applyEventValuesToParams`, `pkg/template/event.go` 111-160,
    puts them over the template defaults by name). The port is bound, defaulted (default shown), or
    without value (no default, no binding: Triggers logs it and leaves `$(tt.params.x)` in, `pkg/sink/sink.go`
    443-445; a warning, `PortState.NO_VALUE`). A binding param the template does not declare is kept
    unused (`event.go` 119-160): a warning, struck through as an undeclared task param;
  - `$(tt.params.x)` is replaced as text anywhere in a resource template (`applyParamToResourceTemplate`,
    `resource.go` 135-153): a use in a run param's value links to that run param port, any other use
    (name, labels, a step's script, ...) to an input row of the run named by its place
    (`metadata.generateName`, `taskSpec.steps.0.script`); such a row passes nothing on;
  - a run param is also one row with a port on both sides, and feeds the Pipeline/Task param of the
    same name (`paramsFromPipelineRun`, pipeline `pkg/reconciler/pipelinerun/resources/apply.go:131-150`); the Pipeline/Task shows its declared
    params, as bound, defaulted or missing over all runs that use it. A run param the resolved
    Pipeline/Task does not declare is ignored by Tekton ("Extra Parameters are allowed",
    tektoncd-pipeline `pkg/reconciler/pipelinerun/resources/validate_params.go:55`;
    `pkg/reconciler/taskrun/validate_taskrun.go:85`): a warning.
  Header edges are never dropped, also where data edges link the same nodes (as runAfter in §8.1).
- Values known before the event are filled in along the chain and shown with `←` (as in §8.1): a
  binding value is used as written apart from its `$(...)` event expressions (`event.go` 129-147),
  the template takes it over its default, a run param gets `$(tt.params.x)` replaced as text, the
  Pipeline/Task param gets the run's value (when all runs using it agree). What only the event
  decides is shown as `$(…)`; a param with only a default shows `= default`. Not modelled: Triggers
  escapes `$(` in a param value to `$$(` (`resource.go` 117-122) and, on a failed JSONPath, falls back
  to the template default (`event.go` 135-141).
- Interceptors listed on the Trigger node as text only (no CEL evaluation, per §13).
- Unresolved binding/template/pipeline refs: dashed node with "?" (TKN-S001/S027).
- Issue badges as in §8.1 (S025–S027, B012).
- *Open Pipeline* in a Pipeline node's context menu: open it in its own graph tab.
  Double-click / Enter / F4: navigate to the YAML.

Implementation: the nodes are `ElementNode`s (a kind, a title, text lines, ports, a fixed column) in a
`PipelineGraph` whose root is the EventListener; they are drawn through the one node model of §8.1; header edges are `EdgeKind.TRIGGER`, port edges `EdgeKind.DATA`. Empty columns are dropped. Inline bindings of
one trigger form one *(inline bindings)* node; a referenced binding, template, Trigger or Pipeline is
one node per resource. A trigger without bindings links straight to its template. Each lint finding
of the shown files goes to the node with the smallest YAML span around it (the entry in the
EventListener, or the referenced resource); the badge shows the worst: ✖ error, ▲ warning, ● weak
warning. Pipeline refs built from `$(tt.params.x)` are dashed but get no "?". Group and listener
selection uses `matchLabels` only (an empty selector selects every Trigger in the project;
`matchExpressions` and `namespaceSelector` are ignored). Of the view toggles *Collapse Nodes* (hides the text lines
and ports) and *Literal Values* apply.

### 8.5 Where a Task or StepAction is used

A Task, ClusterTask or StepAction has no graph of its own (a single node adds little; a graph of its
steps may come later). Its `kind:` key gets a "used by" gutter icon instead
(`ide/usages/UsagesLineMarkerProvider.kt`). A click searches the project and lists the users:

- pipeline tasks with a `taskRef`, in Pipelines, PipelineRun `pipelineSpec`s, embedded
  `pipelineSpec`s and TriggerTemplate PipelineRuns;
- TaskRuns with a `taskRef`, also in TriggerTemplates;
- for a StepAction: steps with a `ref`, in Tasks and embedded `taskSpec`s.

A ref counts only when it resolves to this resource the way the graph resolves it (§6.2, from the
ref's own file), so a same-named copy elsewhere is not counted. Remote (resolver) refs are not
searched. The search runs on click, not while highlighting, so the icon shows no count. Choosing a
user goes to its ref in the YAML; Alt+click or Alt+Enter opens the graph of its top-level Pipeline or
PipelineRun with that task selected.

## 9. Settings

Project level (`.idea/tekton-viewer.xml`, shareable via VCS):
- Task sources (ordered list, §6.1).
- Ignore patterns for unresolved refs.
- Kustomize roots: auto-detect | explicit list; disabled roots.

Application level:
- Task sources (ordered list, §6.1), used by all projects after project sources.
- Ignore patterns for unresolved refs.
- Path to `kustomize` (or use `kubectl kustomize`); timeout.
- Cache in the IDE system dir (not configurable); *Clear cache* button.
- Offline mode (disables all fetching; cached content still used).

One settings page, *Tools | Tekton Task Sources*, with two tabs (Project / Global), each listing
sources with add / edit / remove / reorder and an ignore-pattern box. The source dialog has a
*Test* button that contacts only the location typed in it, without fetching any ref: directory →
number of Tekton resources found; git → the repository URL answers; hub → its API answers; OCI →
the registry's `/v2/` answers, and with docker config credentials the login handshake succeeds
(anonymous tokens are handed out per repository only, so a prefix cannot be checked anonymously);
URL prefix → the host answers.

Rule severities: native inspection profile (no custom UI).

## 10. Performance and threading

- No analysis on the EDT. Inspections are already off-EDT; the tool window builds graph + layout in
  a coroutine / `ReadAction.nonBlocking()` with `coalesceBy` and `expireWith`.
- Kustomize runs only on save / explicit refresh / tool-window selection, debounced; never on
  each keystroke.
- Index-based lookups only; no project-wide PSI walks.
- Dumb mode: tool window shows "Indexing…"; inspections that need the index declare `DumbAware = false`.

## 11. Testing

- Model/analysis: fixture YAML per rule (positive + negative), golden-file tests for stage grouping, layout tests (no node
  overlaps, edges only go left→right, deterministic output, crossing count on fixtures),
  edge-extraction tests (one edge per `$(...)` reference, port states),
  property tests for the `$(...)` parser.
- `plugin`: `BasePlatformTestCase` highlighting tests (`<warning descr=...>` markup), tests that
  only unresolved refs get (settings-only) fixes, kustomize tests with a pinned `kustomize` version in CI (skip if
  absent), source-mapping tests for prefix/suffix, patches and nested overlays.
- Corpus test (`StressTest`, run with `TEKTON_STRESS_DIR=<dir> ./gradlew test --rerun --tests '*StressTest*'`;
  report in `build/stress/`): loads, lints, lays out and paints every file. Corpora:
  `tektoncd/pipeline` `examples/` (all valid by definition, so any non-weak finding outside
  `no-ci/` is a false positive) and `tektoncd/catalog` (old, mostly v1beta1; its remaining
  errors were checked by hand and are real bugs in samples, or refs without a version). With no
  task sources configured, `resolver:` refs report S001 "No task source serves …"; that is
  expected, not a false positive.
- Task sources: pure tests for ref parsing, URLs and the OCI flow against a fake HTTP client;
  `LiveFetchTest` hits GitHub, Artifact Hub and ghcr.io when `TEKTON_LIVE=1`.
- v1beta1 ↔ v1 fixtures for the same pipeline must yield the same findings (except TKN-S019).
- CI: Plugin Verifier against 2025.1 and latest release/EAP.

## 12. Milestones

1. **M1 — Model + graph view** *(done)*: PSI loader, index, graph builder, layered layout, painted graph view with navigation, structure view.
2. **M2 — Static lint** *(done)*: `$(...)` parser, TKN-S rules, inspections, go-to-declaration.
3. **M3 — Resolution** *(done)*: task sources (dir, git, hub, OCI), scopes, cache, unresolved-ref inspection + *Add source* / *Ignore*.
4. **M4 — Kustomize** *(optional)*: renderer, source mapping, ExternalAnnotator, rendered view. Not required for a release; M5–M7 do not depend on it.
5. **M5 — Best practices** *(done)*: TKN-B001..B011 and B013, one inspection each; B012 with M6.
6. **M6 — Extended kinds** *(done)*: StepActions, Pipelines-in-Pipelines, custom tasks, Triggers, EventListener view (§8.4), TKN-B012.
7. **M7 — Marketplace release:**
   - [x] Plugin icon (`META-INF/pluginIcon.svg`, `_dark`), change notes, `LICENSE` (EPL-2.0), `README.md`.
   - [x] Live source fetches checked (`TEKTON_LIVE=1`).
   - [x] Ambiguous refs reported (TKN-S030).
   - [ ] Plugin Verifier clean. Not configured in Gradle on purpose: the `recommended()` IDEs take about 6 GB
     of disk each (archive plus unpacked copy).
   - [ ] runIde smoke test of the graph, EventListener view, usages popup and inspections; the built zip
     installed in a normal IDE.
   - [ ] First upload by hand on the Marketplace (reviewed by JetBrains). Signing and `publishPlugin`
     afterwards: GitHub issue #10.
8. **After the first release:** tracked as GitHub issues #1–#10 (port order, trigger details, steps
   graph, Find Usages, structure view grouping, kustomize (M4), Helm, PipelineRun → TaskRun view,
   publishing from Gradle).

## 13. Decisions log

| Topic | Decision |
|---|---|
| Graph placement | Editor tab, not a side tool window: too narrow for wide pipelines |
| Trigger node contents | What each interceptor checks replaces the plain "interceptor x" lines; the event fields the bindings read are the Trigger's out-ports, so binding params became pass-through rows (an edge comes in, the value goes on). Extensions are not checked against what interceptors add: a custom interceptor can add anything |
| Template param uses outside run params | A `$(tt.params.x)` in a run's name, labels or inline Task script gets an input row on the run, named by its path, instead of an edge into the header (user's choice). The row is bound, has no out-port, and is never flagged as undeclared by the target |
| Selection keeps edge widths | Highlighted edges were drawn 1px wider; with 2.5px structure edges that read as every line growing. Dimming the rest is the only selection cue for edges (user's choice) |
| Arrow heads outside port dots | An edge into a port ends at the dot's rim, so its arrow head is not hidden under the dot (user's request; dropping arrows was the alternative) |
| Ambiguous refs | TKN-S030, warning (user's choice). Not a Tekton rule: a cluster cannot hold two resources of one kind and name in a namespace, so this only arises from how a repo is laid out. Copies told apart by version or by folder nearness are not reported. Project files only; task sources keep their "also in (shadowed)" note |
| License | EPL-2.0, as the author's Nim plugin (user's choice) |
| Plugin icon | A small pipeline graph (one node feeding two) in the New UI blue; not Tekton's logo, which is a trademark (user's choice) |
| Tekton parity | Every lint rule and all graph drawing logic follow Tekton's source code (validation in `pkg/apis/pipeline/v1/*_validation.go`, run-time behaviour in `pkg/reconciler/`, variables in `pkg/substitution/`), checked against it, never guessed. Rules Tekton enforces are errors. Deviations: param and result name format is a warning, though Tekton rejects it |
| Data source | Static YAML only; kustomize via binary (optional milestone M4); Helm later |
| Issue types | Static definition lint + best practices; no runtime/performance |
| Form factor | IntelliJ plugin, Kotlin, 2025.1+ |
| Interaction | Read-only: visualization + linting; no completion / YAML edits; the only quick fixes (Add source, Ignore) change plugin settings |
| View | Custom-painted Swing graph, in-house layered layout, no libraries/web |
| Structure view | Tekton-aware Structure view / File Structure popup (§8.3) alongside the graph |
| Parameter flow | Ports on nodes (params in, results out), one edge per `$(...)` reference; sources/sinks as view toggles; default on: pipeline params, literal values; off: pipeline results, workspaces, collapse (never automatic). Toggles persisted per project, last-used becomes the default |
| Graph interaction | Click port pins the value trace, hover shows a tooltip, double-click navigates to YAML |
| Toolbar toggle icons | Built-in platform icons, so they follow themes: params `Nodes.Parameter`, results `General.Export`, workspaces `Nodes.Folder`, literal values `Debugger.Value`, collapse `Actions.Collapseall` |
| S-rules checked against Tekton's source | Each structural check was audited against tektoncd/pipeline and tektoncd/triggers (validation webhooks and reconcilers). Error means Tekton rejects it or the run fails; checks Tekton does not make (undeclared workspace refs, duplicate results) are warnings; feature-flag-gated features (Pipelines-in-Pipelines, CEL `when`) are warnings naming the flag |
| Restorable graph tabs | A small `VirtualFileSystem` (`tekton-graph://`) instead of `LightVirtualFile`'s `mock://`, which the IDE cannot resolve when it reopens last session's tabs; the URL carries everything needed, so nothing is stored elsewhere |
| EventListener view | Reuses the pipeline graph's layout and painter with `ElementNode`s, rather than a second component; lint findings become node badges by YAML span. Graph keys ignore modified keystrokes, so Ctrl+F4 (close tab) reaches the IDE |
| Moves off the canvas | The whole graph shifts to fit, rather than pushing back only the node, which could land on another (user's choice, issue #13) |
| Restart on update | `require-restart` in `plugin.xml`: installing, updating or removing the plugin needs an IDE restart, because a reload in a running IDE left the Tekton index empty. Can go once the plugin unloads cleanly (issue #12) |
| Manual layout | Nodes are draggable; positions are offsets on the automatic layout, remembered per graph in workspace state; *Reset Layout* toolbar button restores the automatic layout |
| Rendering toolkit | Swing for now. JavaFX rejected (not shipped, large natives). Compose/Jewel possible later: layout code is toolkit-independent (outputs coordinates), only the painter would change |
| External refs | Persistent task sources (dir, git, hub, OCI, URL prefix), global or project scope |
| Git sources | Raw-file fetch over HTTPS, no clone: one file per ref, no git binary or credentials; name refs need a directory source |
| `cluster` resolver | Only via same-named Task in a directory source, else ignorable |
| `http` resolver | Fetched only under a URL prefix source the user added: files must not choose which hosts the IDE contacts |
| Tekton API | v1 + v1beta1 (deprecated warning) |
| Extra kinds | StepActions, Pipelines-in-Pipelines, Triggers, custom tasks |
| Triggers depth | Params only (bindings ↔ template, `$(tt.params.x)`); no interceptor/CEL linting |
| EventListener view | Graph EventListener → Triggers → bindings/templates → runs → Pipelines, opens the pipeline graph in its own tab (§8.4). Started header-only (it answered "what does this event start?"); param ports added on request: a template param is one pass-through row (a defaulted param shows a hollow input but a bound output: it passes its default on), ports run along the whole chain to the Pipeline/Task, header edges always stay |
| Duplicated trigger config | TKN-B012, weak warning; bindings, interceptors, near-identical templates and PipelineRun fields; only within one EventListener; triggers only (no cross-Pipeline duplicate detection for now). Findings sit on the EventListener (the inline binding/interceptor, the template ref, or the `triggerRef`), so they show in the file that wires the copies together |
| Same-name resources | Decided by version (`taskRef.version` vs `app.kubernetes.io/version` label or folder); unknown version = unresolved, never a guess; fixture folders and same-tree preference as heuristics (§6.2) |
| Pipelines-as-Code | `.tekton/` Tasks/Pipelines and annotated files are inlined as PaC does, so propagation applies (§6.2) |
| Tekton semantics | Checked against Tekton/PaC sources: nested and indexed `$(...)` refs, `matrix.include`, refs in inline steps order tasks, pipeline params beat embedded defaults, `workspace:` defaults to the binding name, `properties` → object |
| Graph navigation | Double-click (not Ctrl+Click) navigates to the YAML; a child pipeline opens in its own graph tab from the context menu, no in-place drill-down |
| Child pipelines | Child Pipeline params/workspaces reuse S002–S006 (same messages, "Pipeline 'x'"); S022 is only the cycle. An embedded `pipelineSpec` opens in its own graph tab too, found by its pipeline task's name |
| StepAction rules | All StepAction checks are one rule, TKN-S021, in *Params & workspaces*; missing and extra step params are errors because Tekton fails the TaskRun on both. StepActions also get the container best practices (B001/B002/B004/B007/B013, B005, B009) |
| Triggers rules | S025 and S027 are in *Params & workspaces*. Trigger refs resolve like task refs (same file, project index, directory sources), never remotely. Interceptors and CEL are not checked (§13) |
| TaskRun | Modelled so TriggerTemplates can lint the runs they create (S026); a standalone TaskRun gets the same rules: S015 for required params and workspaces, S004 on values (an object value is merged with the param's default first, as Tekton does), taskSpec checked like an inline task that receives the run's params. Any `taskRef` kind other than ClusterTask means Task, as in Tekton's TaskRun reconciler |
| Graph tabs | One editor tab per pipeline, named after it (plus folders for same-named ones); no pipeline selector, no switching pipelines by caret |
| Graph preview | Pipeline YAML opens in `TextEditorWithPreview` (via the experimental `TextEditorWithPreviewProvider`), text-only by default; the preview follows the caret within its file |
| CLI | Never; single Gradle module |
| Distribution / license | JetBrains Marketplace, Apache-2.0 |

## 14. Marketplace identity (proposed)

Aligned with the existing plugin *Nim using nimlangserver* (`com.laamella.nim`, vendor Laamella Gad).

| Field | Proposal | Notes |
|---|---|---|
| Plugin ID | `com.laamella.tekton` | Same reverse-domain scheme, short name; **permanent once published** |
| Display name | *Tekton Pipelines: Viewer & Lint* | Names both halves: graph view and IDE warnings/errors |
| Vendor | Laamella Gad | Existing Marketplace vendor `laamella-gad` |
| Source / issues | `github.com/laamella-gad/tekton-intellij-plugin` (issues: GitHub Issues) | Same owner as the Nim plugin, which moved from Codeberg to GitHub |
| Copyright | `2026 Laamella Gad` | |
| Description disclaimer | "Community plugin, not supported by JetBrains or the Tekton project / CD Foundation." | Same pattern as the Nim plugin |

## 15. Open questions

None currently.
