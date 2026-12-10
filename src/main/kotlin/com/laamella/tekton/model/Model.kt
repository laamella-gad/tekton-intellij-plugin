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
)

data class ParamValue(val name: String, val value: Value, val source: SourceRef)

data class ResultDecl(val name: String, val type: ParamType, val description: String?, val source: SourceRef)

data class PipelineResult(val name: String, val value: Value, val source: SourceRef)

data class WorkspaceDecl(val name: String, val optional: Boolean, val readOnly: Boolean, val source: SourceRef)

/** `workspaces:` entry of a PipelineTask or PipelineRun: task workspace [name] ← pipeline [workspace]. */
data class WorkspaceBinding(val name: String, val workspace: String?, val subPath: String?, val source: SourceRef)

data class WhenExpr(val input: String, val operator: String, val values: List<String>, val cel: String?, val source: SourceRef) {
    fun display(): String = cel ?: "$input $operator ${values.joinToString(", ", "[", "]")}"

    /** All strings that may contain `$(...)` references. */
    fun texts(): List<String> = listOfNotNull(cel, input) + values
}

data class Step(val name: String?, val image: String?, val ref: String?, val source: SourceRef)

sealed interface Ref {
    val source: SourceRef

    /** `taskRef: {name: x, kind: Task}` */
    data class Local(val name: String, val kind: String?, override val source: SourceRef) : Ref

    /** `taskRef: {resolver: hub, params: [...]}` */
    data class Resolver(val resolver: String, val params: List<ParamValue>, override val source: SourceRef) : Ref

    fun display(): String = when (this) {
        is Local -> name
        is Resolver -> {
            val name = params.firstOrNull { it.name == "name" }?.value?.display()
            val ver = params.firstOrNull { it.name == "version" || it.name == "revision" }?.value?.display()
            "$resolver: ${name ?: "?"}" + (ver?.let { "@$it" } ?: "")
        }
    }
}

sealed interface TaskTarget {
    data class TaskByRef(val ref: Ref) : TaskTarget
    data class InlineTask(val spec: Task) : TaskTarget
    data class PipelineByRef(val ref: Ref) : TaskTarget
    data class InlinePipeline(val spec: Pipeline) : TaskTarget
    data class Custom(val apiVersion: String, val kind: String, val name: String?) : TaskTarget
    data object Missing : TaskTarget

    fun display(): String = when (this) {
        is TaskByRef -> ref.display()
        is InlineTask -> "(inline task)"
        is PipelineByRef -> "pipeline: " + ref.display()
        is InlinePipeline -> "(inline pipeline)"
        is Custom -> "custom: $kind" + (name?.let { " $it" } ?: "")
        Missing -> "(no taskRef)"
    }
}

data class Matrix(val params: List<ParamValue>, val source: SourceRef)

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
)

sealed interface TektonResource {
    val apiVersion: String
    val kind: String
    val name: String
    val source: SourceRef
    val nameSource: SourceRef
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
                ParamSpec(p.name, type, p.value, "propagated from the PipelineRun", p.source)
            }
            return if (propagated.isEmpty()) spec else spec.copy(params = spec.params + propagated)
        }
}

/** Any other Tekton kind (TaskRun, StepAction, Trigger kinds, ...): recognised and listed, not modelled yet. */
data class OtherResource(
    override val apiVersion: String,
    override val kind: String,
    override val name: String,
    override val source: SourceRef,
    override val nameSource: SourceRef = source,
) : TektonResource

/** Looks up Tasks/Pipelines by local name. Implemented by the IDE layer over the project index. */
fun interface TaskResolver {
    fun resolve(ref: Ref.Local, wantPipeline: Boolean): TektonResource?

    companion object {
        val NONE = TaskResolver { _, _ -> null }

        fun of(resources: Collection<TektonResource>) = TaskResolver { ref, wantPipeline ->
            resources.firstOrNull { r ->
                r.name == ref.name &&
                    (if (wantPipeline) r is Pipeline else (r is Task && (ref.kind == null || ref.kind == r.kind)))
            }
        }
    }
}
