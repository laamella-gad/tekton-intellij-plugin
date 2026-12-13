package com.laamella.tekton.model

/**
 * Plain data model of Tekton resources. Free of PSI (by convention) so analysis and layout can be
 * tested on hand-built models. Every element carries a [SourceRef] for navigation back to YAML.
 */
/** [file] is a VFS URL. */
data class SourceRef(val file: String, val startOffset: Int, val endOffset: Int) {
    companion object {
        val NONE = SourceRef("", 0, 0)
    }
}

enum class ParamType { STRING, ARRAY, OBJECT }

/**
 * A scalar somewhere in a spec, with its YAML [path] (e.g. `steps.0.script`), so rules can scan
 * every place a `$(...)` reference may appear.
 */
data class Text(val text: String, val path: String, val source: SourceRef) {
    val key: String get() = path.substringAfterLast('.')
}

/** A param value or default as written: a scalar, a list of scalars, or a map of scalars. */
sealed interface Value {
    val source: SourceRef

    data class Str(val text: String, override val source: SourceRef) : Value
    data class Arr(val items: List<Str>, override val source: SourceRef) : Value
    data class Obj(val entries: Map<String, Str>, override val source: SourceRef) : Value

    /** All scalar strings inside this value, in YAML order. */
    fun strings(): List<Str> = when (this) {
        is Str -> listOf(this)
        is Arr -> items
        is Obj -> entries.values.toList()
    }

    /** Short single-line rendering for display. */
    fun display(): String = when (this) {
        is Str -> text
        is Arr -> items.joinToString(", ", "[", "]") { it.text }
        is Obj -> entries.entries.joinToString(", ", "{", "}") { "${it.key}: ${it.value.text}" }
    }
}

data class ParamSpec(
    val name: String,
    val type: ParamType,
    val default: Value?,
    val description: String?,
    val source: SourceRef,
    val nameSource: SourceRef = source,
    /** Not written in YAML: propagated from a PipelineRun into its embedded spec. */
    val implicit: Boolean = false,
    /** Keys under `properties` of an object param; null when absent (any keys allowed). */
    val properties: List<String>? = null,
    /** The `type:` as written, when written; [type] is the type Tekton infers. */
    val typeText: String? = null,
    val typeSource: SourceRef? = null,
    /** [default] is the value a PipelineRun passes, which Tekton uses as is, not resolved like a default. */
    val fromRun: Boolean = false,
)

data class ParamValue(val name: String, val value: Value, val source: SourceRef, val nameSource: SourceRef = source)

data class ResultDecl(
    val name: String, val type: ParamType, val description: String?, val source: SourceRef,
    val nameSource: SourceRef = source,
    /** The result has a `value:` (e.g. from step results), so the task need not write it. */
    val hasValue: Boolean = false,
)

data class PipelineResult(val name: String, val value: Value, val source: SourceRef)

data class WorkspaceDecl(
    val name: String, val optional: Boolean, val readOnly: Boolean, val source: SourceRef,
    val nameSource: SourceRef = source,
    /** Not written in YAML: propagated from a PipelineRun into its embedded spec. */
    val implicit: Boolean = false,
)

/** `workspaces:` entry of a PipelineTask or PipelineRun: task workspace [name] ← pipeline [workspace]. */
data class WorkspaceBinding(
    val name: String, val workspace: String?, val subPath: String?, val source: SourceRef,
    val nameSource: SourceRef = source,
)

data class WhenExpr(val input: String, val operator: String, val values: List<String>, val cel: String?, val source: SourceRef) {
    fun display(): String = cel ?: "$input $operator ${values.joinToString(", ", "[", "]")}"

    /** All strings that may contain `$(...)` references. */
    fun texts(): List<String> = listOfNotNull(cel, input) + values
}

/**
 * A Task step. [ref] points at a StepAction (`ref: {name: x}` or a resolver ref), which then gets
 * [params]. [keys] are the step's own keys with their sources, for rules on which keys may combine.
 */
data class Step(
    val name: String?, val image: String?, val ref: Ref?, val source: SourceRef,
    val params: List<ParamValue> = emptyList(),
    val keys: Map<String, SourceRef> = emptyMap(),
)

sealed interface Ref {
    val source: SourceRef

    /**
     * `taskRef: {name: x, kind: Task}`. [version] is the non-standard `version` field used by
     * Konflux-style repos; it is matched against the `app.kubernetes.io/version` label.
     */
    data class Local(val name: String, val kind: String?, override val source: SourceRef, val version: String? = null) : Ref

    /** `taskRef: {resolver: hub, params: [...]}` */
    data class Resolver(val resolver: String, val params: List<ParamValue>, override val source: SourceRef) : Ref

    fun display(): String = when (this) {
        is Local -> name + (version?.let { "@$it" } ?: "")
        is Resolver -> {
            fun p(n: String) = params.firstOrNull { it.name == n }?.value?.display()
            val name = p("name") ?: p("pathInRepo")?.trimStart('/') ?: p("url")?.substringAfterLast('/')
            val ver = params.firstOrNull { it.name == "version" || it.name == "revision" }?.value?.display()
            "$resolver: ${name ?: "?"}" + (ver?.let { "@$it" } ?: "")
        }
    }
}

sealed interface TaskTarget {
    data class TaskByRef(val ref: Ref) : TaskTarget
    /** An embedded `taskSpec`, or a Task that Pipelines-as-Code inlines ([origin] says from where). */
    data class InlineTask(val spec: Task, val origin: String? = null) : TaskTarget
    data class PipelineByRef(val ref: Ref) : TaskTarget
    data class InlinePipeline(val spec: Pipeline) : TaskTarget
    /** A custom task (CustomRun): `taskRef`/`taskSpec` with an `apiVersion` or a kind other than Task. Either may be empty when missing. */
    data class Custom(val apiVersion: String, val kind: String, val name: String?, val source: SourceRef = SourceRef.NONE, val inline: Boolean = false) : TaskTarget
    data object Missing : TaskTarget

    fun display(): String = when (this) {
        is TaskByRef -> ref.display()
        is InlineTask -> origin ?: "(inline task)"
        is PipelineByRef -> "pipeline: " + ref.display()
        is InlinePipeline -> "(inline pipeline)"
        is Custom -> "custom: ${kind.ifEmpty { "?" }}" + (name?.let { " $it" } ?: "")
        Missing -> "(no taskRef)"
    }
}

/** [include] holds the params of all `matrix.include` entries. */
data class Matrix(val params: List<ParamValue>, val source: SourceRef, val include: List<ParamValue> = emptyList())

data class PipelineTask(
    val name: String,
    val target: TaskTarget,
    val params: List<ParamValue>,
    val workspaces: List<WorkspaceBinding>,
    val runAfter: List<String>,
    val whenExprs: List<WhenExpr>,
    val matrix: Matrix?,
    val source: SourceRef,
    val nameSource: SourceRef = source,
    /** Every scalar of the PipelineTask outside an embedded `taskSpec`/`pipelineSpec` (pipeline scope). */
    val texts: List<Text> = emptyList(),
    /** Which of `taskRef`, `taskSpec`, `pipelineRef`, `pipelineSpec` are present (TKN-S012). */
    val targetKeys: List<String> = emptyList(),
    /** One source per [runAfter] entry. */
    val runAfterSources: List<SourceRef> = emptyList(),
    val pipelineResources: List<SourceRef> = emptyList(),
)

sealed interface TektonResource {
    val apiVersion: String
    val kind: String
    val name: String
    val source: SourceRef
    val nameSource: SourceRef

    /** The `app.kubernetes.io/version` label, if any. */
    val version: String? get() = null

    /** `resources:` keys (PipelineResources), removed in v1. */
    val pipelineResources: List<SourceRef> get() = emptyList()
}

data class Task(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val params: List<ParamSpec>,
    val results: List<ResultDecl>,
    val workspaces: List<WorkspaceDecl>,
    val steps: List<Step>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    override val version: String? = null,
    /** Every scalar of the spec except declarations' names and descriptions. */
    val texts: List<Text> = emptyList(),
    override val pipelineResources: List<SourceRef> = emptyList(),
    /** `spec.description`. */
    val description: String? = null,
    /** `metadata.namespace`, if written. */
    val namespace: Text? = null,
    /** Sidecars, modelled like inline steps (name, image, keys). */
    val sidecars: List<Step> = emptyList(),
) : TektonResource

data class Pipeline(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val params: List<ParamSpec>,
    val workspaces: List<WorkspaceDecl>,
    val results: List<PipelineResult>,
    val tasks: List<PipelineTask>,
    val finally: List<PipelineTask>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    override val version: String? = null,
    override val pipelineResources: List<SourceRef> = emptyList(),
    val annotations: Map<String, String> = emptyMap(),
    /** `spec.description`. */
    val description: String? = null,
    /** `metadata.namespace`, if written. */
    val namespace: Text? = null,
    /** `spec.displayName` (tektoncd/pipeline `pkg/apis/pipeline/v1/pipeline_types.go:116`). */
    val displayName: String? = null,
) : TektonResource {
    val allTasks: List<PipelineTask> get() = tasks + finally
}

data class PipelineRun(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val pipelineRef: Ref?,
    val pipelineSpec: Pipeline?,
    val params: List<ParamValue>,
    val workspaces: List<WorkspaceBinding>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    val annotations: Map<String, String> = emptyMap(),
    /** `spec.timeouts`: `pipeline`, `tasks`, `finally`. */
    val timeouts: Map<String, Text> = emptyMap(),
    override val pipelineResources: List<SourceRef> = emptyList(),
) : TektonResource {
    /**
     * The embedded pipeline as Tekton runs it. Params of the run are propagated into an embedded
     * `pipelineSpec` even when the spec does not declare them ("propagated parameters"), so they
     * are added as implicit declarations, typed from the passed value.
     */
    val effectivePipelineSpec: Pipeline?
        get() {
            val spec = pipelineSpec ?: return null
            val declared = spec.params.map { it.name }.toSet()
            val propagated = params.filter { it.name !in declared }.map { p ->
                val type = when (p.value) {
                    is Value.Str -> ParamType.STRING
                    is Value.Arr -> ParamType.ARRAY
                    is Value.Obj -> ParamType.OBJECT
                }
                ParamSpec(p.name, type, p.value, "propagated from the PipelineRun", p.source, p.nameSource, implicit = true)
            }
            // Workspaces bound by the run propagate the same way ("propagated workspaces").
            val declaredWs = spec.workspaces.map { it.name }.toSet()
            val propagatedWs = workspaces.filter { it.name !in declaredWs }.map {
                WorkspaceDecl(it.name, optional = false, readOnly = false, source = it.source, nameSource = it.nameSource, implicit = true)
            }
            if (propagated.isEmpty() && propagatedWs.isEmpty()) return spec
            return spec.copy(params = spec.params + propagated, workspaces = spec.workspaces + propagatedWs)
        }
}

/** A TaskRun: runs [taskRef] or the embedded [taskSpec]. Modelled for TriggerTemplates (TKN-S026). */
data class TaskRun(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val taskRef: Ref?,
    val taskSpec: Task?,
    val params: List<ParamValue>,
    val workspaces: List<WorkspaceBinding>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
) : TektonResource

/**
 * A StepAction (`tekton.dev/v1beta1`): a reusable step that Task steps reference with `ref:`.
 * [keys] are the spec's own keys with their sources; [texts] every scalar of the spec.
 */
data class StepAction(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val params: List<ParamSpec>,
    val results: List<ResultDecl>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    override val version: String? = null,
    val texts: List<Text> = emptyList(),
    val keys: Map<String, SourceRef> = emptyMap(),
    val description: String? = null,
) : TektonResource

// ---- Triggers (triggers.tekton.dev) ----

/**
 * One entry of a TriggerTemplate's `resourcetemplates`. [resource] is set when it is a Tekton kind
 * the loader models (a PipelineRun, say); its sources point into the template.
 */
data class ResourceTemplate(val apiVersion: String?, val kind: String?, val source: SourceRef, val resource: TektonResource?)

/**
 * A TriggerTemplate. [texts] holds every scalar of the spec (paths `params.0.name`,
 * `resourcetemplates.0.spec...`), for `$(tt.params.x)` and for comparing templates.
 */
data class TriggerTemplate(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val params: List<ParamSpec>,
    val templates: List<ResourceTemplate>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    val texts: List<Text> = emptyList(),
) : TektonResource

/** A TriggerBinding or ClusterTriggerBinding ([kind]). Values are JSONPath-ish text: `$(body.x)`. */
data class TriggerBinding(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val params: List<ParamValue>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
) : TektonResource

/**
 * One entry of a trigger's `bindings`: a reference ([ref], with [kind] TriggerBinding or
 * ClusterTriggerBinding) or an inline `name`/`value` param. [canon] is the entry normalized,
 * key order ignored, for duplicate detection.
 */
data class BindingEntry(
    val ref: String?, val kind: String?, val name: String?, val value: String?,
    val source: SourceRef, val canon: String,
    val refSource: SourceRef = source,
)

/** A trigger's `template`: by [ref], or an inline [spec]. */
data class TemplateEntry(val ref: String?, val spec: TriggerTemplate?, val source: SourceRef, val refSource: SourceRef = source)

/**
 * An interceptor: [label] is its `ref.name` (cel, github, ...), "webhook", or the key of a v1alpha1
 * interceptor (`cel:`, `github:`, ...); [canon] as for [BindingEntry]. [params] are its `params` by
 * name (for a v1alpha1 or webhook interceptor: the fields under its key) as plain values: a String,
 * a List or a Map. [clusterScoped] is false for a `ref.kind: NamespacedInterceptor`.
 */
data class Interceptor(
    val label: String, val name: String?, val source: SourceRef, val canon: String,
    val params: Map<String, Any?> = emptyMap(),
    val clusterScoped: Boolean = true,
)

/**
 * A trigger spec: inside a Trigger resource, or one entry of an EventListener's `triggers`.
 * In an EventListener an entry may instead name a Trigger resource ([triggerRef]).
 */
data class TriggerSpec(
    val name: String?,
    val bindings: List<BindingEntry>,
    val template: TemplateEntry?,
    val interceptors: List<Interceptor>,
    val source: SourceRef,
    val nameSource: SourceRef = source,
    val triggerRef: Ref.Local? = null,
    /** `serviceAccountName`: the account the sink creates this trigger's resources with. */
    val serviceAccountName: String? = null,
)

data class Trigger(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val spec: TriggerSpec,
    val labels: Map<String, String>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    /** `metadata.namespace`, if written. */
    val namespace: String? = null,
) : TektonResource

/** A `matchExpressions` entry. */
data class LabelExpression(val key: String, val operator: String, val values: List<String>)

/** A `labelSelector`: a Trigger must match all of it, so an empty one matches every Trigger. */
data class LabelSelector(val matchLabels: Map<String, String>, val matchExpressions: List<LabelExpression>)

/** Which Trigger resources are served: the `labelSelector`, if any, and `namespaceSelector.matchNames`. */
data class TriggerSelector(val labels: LabelSelector?, val namespaces: List<String>)

/** An EventListener `triggerGroups` entry: shared interceptors, Triggers selected by [selector]. */
data class TriggerGroup(val name: String, val interceptors: List<Interceptor>, val selector: TriggerSelector, val source: SourceRef)

data class EventListener(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    val triggers: List<TriggerSpec>,
    val groups: List<TriggerGroup>,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    /** `spec.labelSelector` and `spec.namespaceSelector`: Trigger resources this listener also serves. */
    val selector: TriggerSelector = TriggerSelector(null, emptyList()),
    /** `metadata.namespace`, if written. */
    val namespace: String? = null,
) : TektonResource

/** Any other Tekton kind (CustomRun, Interceptors, ...): recognised and listed, not modelled. */
data class OtherResource(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
    override val pipelineResources: List<SourceRef> = emptyList(),
) : TektonResource

/** Why a ref did not resolve, when the resolver knows more than "not found". */
sealed interface Unresolved {
    /** A fetch or directory scan is under way; rules needing the target wait for it. */
    data object Pending : Unresolved
    /** An ignore pattern matches the ref. */
    data object Ignored : Unresolved
    /** A remote ref that no configured task source serves. */
    data object NoSource : Unresolved
    /** A source serves the ref, but fetching failed or the content lacks the resource. */
    data class Failed(val message: String) : Unresolved
}

/**
 * Looks up the Task/Pipeline a ref points at. Implemented by the IDE layer over the project index
 * and the task sources (design §6.2).
 */
fun interface TaskResolver {
    fun resolve(ref: Ref, wantPipeline: Boolean): TektonResource?

    /** Why [ref] did not resolve; null when there is nothing more to say than "not found". */
    fun whyNot(ref: Ref, wantPipeline: Boolean): Unresolved? = null

    /**
     * Other task sources that would also serve [ref], which resolved to [found]: shadowed by the
     * one that won. Labels for display; never fetches.
     */
    fun alsoIn(ref: Ref, wantPipeline: Boolean, found: TektonResource): List<String> = emptyList()

    /**
     * When other project files define [ref] just as well as [found] ([Versions.ties]): the files, [found]'s
     * first, as labels for display. Empty when the choice is clear.
     */
    fun ambiguous(ref: Ref, wantPipeline: Boolean, found: TektonResource): List<String> = emptyList()

    companion object {
        val NONE = TaskResolver { _, _ -> null }

        fun of(resources: Collection<TektonResource>) = TaskResolver { ref, wantPipeline ->
            if (ref !is Ref.Local) return@TaskResolver null
            Versions.pick(resources.filter { r -> r.name == ref.name &&
                (if (wantPipeline) r is Pipeline else (r !is Pipeline && r !is OtherResource && (ref.kind ?: "Task") == r.kind)) }, ref.version)
        }
    }
}

/**
 * Chooses between resources that share a name, using the `app.kubernetes.io/version` label (or a
 * version-like folder name such as `task/x/0.4/`) and the version asked for in the ref.
 */
object Versions {
    private val FOLDER = Regex("""/(\d+(?:\.\d+)*)/""")

    fun of(r: TektonResource): String? = r.version ?: FOLDER.findAll(r.source.file).lastOrNull()?.groupValues?.get(1)

    private val FIXTURE = Regex("/(golden|testdata|test-data|fixtures?)/")

    /**
     * No version, `current` or `latest`: the highest version (on a tie, the last candidate found; see
     * [ties]). Any other version: the candidate with exactly that version, or null when absent.
     *
     * When [from] (the referencing file) is given, two heuristics apply first: resources under a
     * test-fixture folder (`golden`, `testdata`, `fixtures`) only match refs from inside that same
     * folder, and a ref without a version prefers the copies sharing the most folders with [from],
     * so `task/x/0.2/tests/p.yaml` gets `task/x/0.2/x.yaml`.
     */
    fun pick(all: List<TektonResource>, wanted: String?, from: String? = null): TektonResource? {
        val candidates = narrow(all, wanted, from)
        if (candidates.isEmpty()) return null
        if (wanted == null || wanted == "current" || wanted == "latest") {
            if (candidates.size == 1) return candidates[0]
            return candidates.withIndex().maxWithOrNull(compareBy<IndexedValue<TektonResource>, String?>(::compare) { of(it.value) }
                .thenByDescending { it.index })?.value
        }
        // Konflux asks for the minor version (`0.1`) of a folder `x/0.1/` whose label is the full
        // version (`0.1.2`): an exact label wins, then the folder, then the highest label `wanted.*`.
        return candidates.firstOrNull { it.version == wanted }
            ?: candidates.firstOrNull { folder(it) == wanted }
            ?: candidates.filter { it.version?.startsWith("$wanted.") == true }.maxWithOrNull(compareBy(::compare) { it.version })
    }

    /**
     * The candidates other than [picked] that [pick] found just as good: same version, same folder
     * nearness to [from]. [pick] chose among them by the order they were found, so the choice is
     * arbitrary (TKN-S030). In a cluster a name is unique per kind and namespace, so Tekton itself
     * never has to choose.
     */
    fun ties(all: List<TektonResource>, wanted: String?, from: String?, picked: TektonResource): List<TektonResource> =
        narrow(all, wanted, from).filter { it !== picked && of(it) == of(picked) && folder(it) == folder(picked) }

    private fun narrow(all: List<TektonResource>, wanted: String?, from: String?): List<TektonResource> {
        var candidates = all
        if (from != null) {
            candidates = candidates.filter { r ->
                val m = FIXTURE.find(r.source.file) ?: return@filter true
                from.startsWith(r.source.file.substring(0, m.range.last + 1))
            }
            if (wanted == null && candidates.size > 1) {
                val shared = candidates.associateWith { sharedFolders(it.source.file, from) }
                val best = shared.values.max()
                candidates = candidates.filter { shared[it] == best }
            }
        }
        return candidates
    }

    private fun folder(r: TektonResource): String? = FOLDER.findAll(r.source.file).lastOrNull()?.groupValues?.get(1)

    private fun sharedFolders(a: String, b: String): Int =
        a.split('/').dropLast(1).zip(b.split('/').dropLast(1)).takeWhile { (x, y) -> x == y }.count()

    /** Numeric, part-by-part comparison; null sorts lowest. */
    fun compare(a: String?, b: String?): Int {
        if (a == null || b == null) return if (a == b) 0 else if (a == null) -1 else 1
        val pa = a.split('.', '-').map { it.toIntOrNull() ?: -1 }
        val pb = b.split('.', '-').map { it.toIntOrNull() ?: -1 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val c = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }
}
