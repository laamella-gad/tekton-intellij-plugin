package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

enum class PortState { BOUND, DEFAULTED, MISSING_REQUIRED, UNKNOWN, UNUSED, MATRIX }

data class Port(
    val name: String,
    val type: ParamType?,
    val state: PortState,
    /** Display value: the literal value or the default, null when the value is only references. */
    val literal: String?,
    /** Full value expression as written, for tooltips. */
    val expression: String?,
    /** Where Ctrl+Click on the port goes. */
    val source: SourceRef?,
    /** True for results of unresolved tasks that are only known from downstream references. */
    val inferred: Boolean = false,
)

sealed interface Node {
    val id: String
    val title: String
    val source: SourceRef?
}

data class TaskNode(
    override val id: String,
    val task: PipelineTask,
    val isFinally: Boolean,
    /** The Task / Pipeline the PipelineTask points at, null if unresolved or custom. */
    val resolved: TektonResource?,
    val inputs: List<Port>,
    val outputs: List<Port>,
    val workspaces: List<Port>,
    /** YAML order, used to break ties in the layout. */
    val order: Int,
) : Node {
    override val title get() = task.name
    override val source get() = task.nameSource
    val isCustom get() = task.target is TaskTarget.Custom
    val isUnresolved get() = resolved == null && (task.target is TaskTarget.TaskByRef || task.target is TaskTarget.PipelineByRef)
}

data class PipelineParamsNode(override val outputs: List<Port>, override val source: SourceRef?) : Node, HasOutputs {
    override val id get() = PARAMS
    override val title get() = "Pipeline params"
}

data class PipelineResultsNode(override val inputs: List<Port>, override val source: SourceRef?) : Node, HasInputs {
    override val id get() = RESULTS
    override val title get() = "Pipeline results"
}

data class PipelineWorkspacesNode(override val outputs: List<Port>, override val source: SourceRef?) : Node, HasOutputs {
    override val id get() = WORKSPACES
    override val title get() = "Pipeline workspaces"
}

interface HasOutputs { val outputs: List<Port> }
interface HasInputs { val inputs: List<Port> }

const val PARAMS = "\$params"
const val RESULTS = "\$results"
const val WORKSPACES = "\$workspaces"

/** port == null → the node header. */
data class PortRef(val node: String, val port: String?)

enum class EdgeKind { RUN_AFTER, DATA, WHEN, PIPELINE_PARAM, PIPELINE_RESULT, WORKSPACE }

data class Edge(val from: PortRef, val to: PortRef, val kind: EdgeKind, val expression: String?)

data class PipelineGraph(val pipeline: Pipeline, val nodes: List<Node>, val edges: List<Edge>) {
    val taskNodes: List<TaskNode> get() = nodes.filterIsInstance<TaskNode>()

    fun node(id: String): Node? = nodes.firstOrNull { it.id == id }

    /**
     * Longest-path layers over RUN_AFTER, DATA and WHEN edges between non-finally tasks (design §4.2).
     * Finally tasks form one extra layer after all others. Edges that would close a cycle are ignored.
     */
    fun stages(): List<List<TaskNode>> {
        val main = taskNodes.filter { !it.isFinally }
        val ids = main.map { it.id }.toSet()
        val preds = main.associate { it.id to LinkedHashSet<String>() }
        for (e in edges) {
            if (e.kind != EdgeKind.RUN_AFTER && e.kind != EdgeKind.DATA && e.kind != EdgeKind.WHEN) continue
            if (e.from.node in ids && e.to.node in ids && e.from.node != e.to.node) preds[e.to.node]!!.add(e.from.node)
        }
        val layer = HashMap<String, Int>()
        val visiting = HashSet<String>()
        fun depth(id: String): Int {
            layer[id]?.let { return it }
            if (!visiting.add(id)) return 0 // cycle: break it here
            val d = preds[id]!!.maxOfOrNull { depth(it) + 1 } ?: 0
            visiting.remove(id)
            layer[id] = d
            return d
        }
        main.forEach { depth(it.id) }
        val count = (layer.values.maxOrNull() ?: -1) + 1
        val result = MutableList(count) { ArrayList<TaskNode>() }
        main.forEach { result[layer[it.id]!!].add(it) }
        val fin = taskNodes.filter { it.isFinally }
        if (fin.isNotEmpty()) result.add(ArrayList(fin))
        return result
    }
}

/** Builds the port graph of a Pipeline (design §4.2). */
object GraphBuilder {

    fun build(pipeline: Pipeline, resolver: TaskResolver): PipelineGraph {
        val edges = ArrayList<Edge>()
        val all = pipeline.allTasks
        val taskNames = all.map { it.name }.toSet()

        // Which results are referenced anywhere (for UNUSED and for inferred ports of unresolved tasks).
        val referencedResults = LinkedHashMap<String, LinkedHashSet<String>>()
        fun scanRefs(text: String) {
            VarRefs.find(text).filterIsInstance<VarRef.TaskResult>().forEach {
                referencedResults.getOrPut(it.task) { LinkedHashSet() }.add(it.result)
            }
        }
        all.forEach { pt ->
            (pt.params + (pt.matrix?.params ?: emptyList())).forEach { p -> p.value.strings().forEach { scanRefs(it.text) } }
            pt.whenExprs.forEach { w -> w.texts().forEach(::scanRefs) }
        }
        pipeline.results.forEach { r -> r.value.strings().forEach { scanRefs(it.text) } }

        fun addValueEdges(value: Value, to: PortRef) {
            for (s in value.strings()) {
                for (ref in VarRefs.find(s.text)) {
                    when (ref) {
                        is VarRef.Param -> edges += Edge(PortRef(PARAMS, ref.name), to, EdgeKind.PIPELINE_PARAM, s.text)
                        is VarRef.TaskResult -> if (ref.task in taskNames) {
                            val kind = if (to.node == RESULTS) EdgeKind.PIPELINE_RESULT else EdgeKind.DATA
                            edges += Edge(PortRef(ref.task, ref.result), to, kind, s.text)
                        }
                        else -> {}
                    }
                }
            }
        }

        val nodes = ArrayList<Node>()
        all.forEachIndexed { index, pt ->
            val isFinally = index >= pipeline.tasks.size
            val resolved: TektonResource? = when (val t = pt.target) {
                is TaskTarget.TaskByRef -> (t.ref as? Ref.Local)?.let { resolver.resolve(it, false) }
                is TaskTarget.InlineTask -> t.spec
                is TaskTarget.PipelineByRef -> (t.ref as? Ref.Local)?.let { resolver.resolve(it, true) }
                is TaskTarget.InlinePipeline -> t.spec
                else -> null
            }
            val declParams: List<ParamSpec>? = when (resolved) {
                is Task -> resolved.params
                is Pipeline -> resolved.params
                else -> null
            }
            val passed = pt.params.associateBy { it.name }
            val matrix = pt.matrix?.params?.associateBy { it.name } ?: emptyMap()

            fun boundPort(p: ParamValue, type: ParamType?, state: PortState) =
                Port(p.name, type, state, literalOf(p.value), p.value.display(), p.source)

            val inputs = ArrayList<Port>()
            if (declParams != null) {
                for (spec in declParams) {
                    val p = passed[spec.name]
                    val m = matrix[spec.name]
                    inputs += when {
                        m != null -> boundPort(m, spec.type, PortState.MATRIX)
                        p != null -> boundPort(p, spec.type, PortState.BOUND)
                        spec.default != null -> Port(spec.name, spec.type, PortState.DEFAULTED, spec.default.display(),
                            spec.default.display(), spec.source)
                        else -> Port(spec.name, spec.type, PortState.MISSING_REQUIRED, null, null, pt.source)
                    }
                }
                val declared = declParams.map { it.name }.toSet()
                // Embedded specs receive undeclared params too (Tekton "propagated parameters").
                val embedded = pt.target is TaskTarget.InlineTask || pt.target is TaskTarget.InlinePipeline
                pt.params.filter { it.name !in declared }
                    .forEach { inputs += boundPort(it, null, if (embedded) PortState.BOUND else PortState.UNKNOWN) }
                pt.matrix?.params?.filter { it.name !in declared }
                    ?.forEach { inputs += boundPort(it, null, if (embedded) PortState.MATRIX else PortState.UNKNOWN) }
            } else {
                pt.params.forEach { inputs += boundPort(it, null, PortState.BOUND) }
                pt.matrix?.params?.forEach { inputs += boundPort(it, null, PortState.MATRIX) }
            }

            val used = referencedResults[pt.name] ?: emptySet<String>()
            val outputs = when (resolved) {
                is Task -> resolved.results.map {
                    Port(it.name, it.type, if (it.name in used) PortState.BOUND else PortState.UNUSED, null, null, it.source)
                }
                is Pipeline -> resolved.results.map {
                    Port(it.name, null, if (it.name in used) PortState.BOUND else PortState.UNUSED, null, null, it.source)
                }
                else -> if (pt.target is TaskTarget.Custom) emptyList()
                else used.map { Port(it, null, PortState.BOUND, null, null, null, inferred = true) }
            }

            val declWs: List<WorkspaceDecl>? = when (resolved) {
                is Task -> resolved.workspaces
                is Pipeline -> resolved.workspaces
                else -> null
            }
            // Embedded task specs also receive pipeline workspaces of the same name without a
            // binding (Tekton "propagated workspaces").
            val embeddedTask = pt.target is TaskTarget.InlineTask || pt.target is TaskTarget.InlinePipeline
            val propagatedWs = if (embeddedTask && declWs != null) {
                declWs.filter { d -> pt.workspaces.none { it.name == d.name } && pipeline.workspaces.any { it.name == d.name } }
                    .map { WorkspaceBinding(it.name, it.name, null, it.source) }
            } else emptyList()
            val boundWs = (pt.workspaces + propagatedWs).associateBy { it.name }
            val workspaces = if (declWs != null) {
                declWs.map { d ->
                    val b = boundWs[d.name]
                    val state = when {
                        b != null -> PortState.BOUND
                        d.optional -> PortState.DEFAULTED
                        else -> PortState.MISSING_REQUIRED
                    }
                    val shown = b?.workspace?.let { if (b in propagatedWs) "$it (propagated)" else it }
                    Port(d.name, null, state, shown, shown, b?.source ?: d.source)
                } + pt.workspaces.filter { b -> declWs.none { it.name == b.name } }
                    // Embedded specs accept undeclared workspace bindings (propagated workspaces).
                    .map { Port(it.name, null, if (embeddedTask) PortState.BOUND else PortState.UNKNOWN, it.workspace, it.workspace, it.source) }
            } else {
                pt.workspaces.map { Port(it.name, null, PortState.BOUND, it.workspace, it.workspace, it.source) }
            }

            nodes += TaskNode(pt.name, pt, isFinally, resolved, inputs, outputs, workspaces, index)

            // Edges into this task.
            (pt.params + (pt.matrix?.params ?: emptyList())).forEach { addValueEdges(it.value, PortRef(pt.name, it.name)) }
            pt.runAfter.filter { it in taskNames }.forEach {
                edges += Edge(PortRef(it, null), PortRef(pt.name, null), EdgeKind.RUN_AFTER, "runAfter: $it")
            }
            for (w in pt.whenExprs) {
                for (text in w.texts()) for (ref in VarRefs.find(text)) {
                    val from = when (ref) {
                        is VarRef.Param -> PortRef(PARAMS, ref.name)
                        is VarRef.TaskResult -> if (ref.task in taskNames) PortRef(ref.task, ref.result) else null
                        else -> null
                    }
                    if (from != null) edges += Edge(from, PortRef(pt.name, null), EdgeKind.WHEN, w.display())
                }
            }
            (pt.workspaces + propagatedWs).forEach { b ->
                if (b.workspace != null) edges += Edge(PortRef(WORKSPACES, b.workspace), PortRef(pt.name, b.name), EdgeKind.WORKSPACE, b.workspace)
            }
        }

        // Pipeline params / results / workspaces nodes.
        val usedParams = edges.filter { it.from.node == PARAMS }.mapNotNull { it.from.port }.toSet()
        nodes.add(0, PipelineParamsNode(pipeline.params.map {
            Port(it.name, it.type, if (it.name in usedParams) PortState.BOUND else PortState.UNUSED,
                it.default?.display(), it.default?.display(), it.source)
        }, pipeline.nameSource))
        val usedWs = edges.filter { it.from.node == WORKSPACES }.mapNotNull { it.from.port }.toSet()
        nodes.add(1, PipelineWorkspacesNode(pipeline.workspaces.map {
            Port(it.name, null, if (it.name in usedWs) PortState.BOUND else PortState.UNUSED, null, null, it.source)
        }, pipeline.nameSource))
        nodes += PipelineResultsNode(pipeline.results.map {
            Port(it.name, null, PortState.BOUND, literalOf(it.value), it.value.display(), it.source)
        }, pipeline.nameSource)
        pipeline.results.forEach { addValueEdges(it.value, PortRef(RESULTS, it.name)) }

        // Drop edges pointing at ports that do not exist (e.g. unknown pipeline params) only for the
        // params node: those are still useful as info, so keep them by adding UNKNOWN ports instead.
        val paramsNode = nodes[0] as PipelineParamsNode
        val declared = paramsNode.outputs.map { it.name }.toSet()
        val missing = edges.filter { it.from.node == PARAMS && it.from.port !in declared }.mapNotNull { it.from.port }.distinct()
        if (missing.isNotEmpty()) {
            nodes[0] = paramsNode.copy(outputs = paramsNode.outputs + missing.map { Port(it, null, PortState.UNKNOWN, null, null, null) })
        }
        return PipelineGraph(pipeline, nodes, edges)
    }

    /** The value to show inline: the text if it contains no param/result reference, else null. */
    private fun literalOf(v: Value): String? {
        val refs = v.strings().flatMap { VarRefs.find(it.text) }
        return if (refs.any { it is VarRef.Param || it is VarRef.TaskResult }) null else v.display()
    }
}
