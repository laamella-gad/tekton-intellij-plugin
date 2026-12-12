package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

/**
 * [MISSING_REQUIRED]: no value, which Tekton rejects. [NO_VALUE]: no value, which is accepted: a TriggerTemplate
 * param with neither default nor binding stays `$(tt.params.x)` and Triggers only logs it (sink.go 443-445).
 */
enum class PortState { BOUND, DEFAULTED, MISSING_REQUIRED, NO_VALUE, UNKNOWN, UNUSED, MATRIX }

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
    /** [literal] is the value with pipeline params filled in, not the text as written. */
    val derived: Boolean = false,
    /** For a [derived] value: the filled-in value in full, before [literal] shortened it. */
    val filled: String? = null,
)

/** The colour of a node's header marker. */
enum class Marker { DATA, FINALLY, WORKSPACE, PIPELINE }

/** Where the layout puts a node: by task stages, before or after them, or in the builder's [Node.column]. */
enum class Placement { STAGE, FIRST, LAST, FIXED }

/**
 * A box of the graph. The layout, painter and info panel read only these properties, so every kind of
 * node is drawn and explained the same way; the kinds differ only in what their builder fills in.
 */
sealed interface Node {
    val id: String
    val title: String
    val source: SourceRef?
    /** Ports on the left: values coming in. */
    val inputs: List<Port> get() = emptyList()
    /** Ports on the right: values going out. */
    val outputs: List<Port> get() = emptyList()
    /** Workspace rows on the left, shown with the Workspaces toggle. */
    val workspaces: List<Port> get() = emptyList()
    /** The [outputs] are workspaces: their edges are of kind WORKSPACE. */
    val outputsAreWorkspaces: Boolean get() = false
    /** The [outputs] show their values: the node is where values start (pipeline params, bindings). */
    val outputValues: Boolean get() = false
    /** Each param is one row with a port on both sides; [inputs] and [outputs] are the same params. */
    val passThrough: Boolean get() = false
    /** Text lines between the header and the ports (interceptors, selectors). */
    val lines: List<String> get() = emptyList()
    /** The title in the box: run-time references shortened to `$(…)`. */
    val boxTitle: String get() = title
    val subtitle: String get() = ""
    /** What "Go to …" calls the YAML at [source]. */
    val kindLabel: String
    /** The Task/Pipeline/... this node stands for, when it resolved. */
    val resolved: TektonResource? get() = null
    /** Where "Go to Definition" goes, when that is not [source] itself. */
    val definition: SourceRef? get() = null
    val marker: Marker get() = Marker.DATA
    /** Not a resource of its own (pipeline params, results, workspaces): drawn filled grey and dashed. */
    val synthetic: Boolean get() = false
    /** Drawn dashed: unresolved, or not checked (custom tasks). */
    val dashed: Boolean get() = synthetic || unresolved
    val unresolved: Boolean get() = false
    /** Unresolved because the resolver is still fetching it. */
    val pending: Boolean get() = false
    /** Lint findings located in the YAML this node stands for. */
    val issues: List<Finding> get() = emptyList()
    /** YAML order, to break ties in the layout; -1 for none. */
    val order: Int get() = -1
    val placement: Placement get() = Placement.STAGE
    /** The column for [Placement.FIXED]. */
    val column: Int get() = 0
    /** Shown with these view options. */
    fun visible(opts: ViewOptions): Boolean = true

    /** This node with its [outputs] reordered by the layout. */
    fun withOutputs(outputs: List<Port>): Node

    /** The worst problem: lint findings, a required value not passed (Tekton rejects it), a value nobody declares. */
    val severity: Severity?
        get() {
            val ports = inputs + outputs + workspaces
            return listOfNotNull(
                issues.minByOrNull { it.severity.ordinal }?.severity,
                Severity.ERROR.takeIf { ports.any { it.state == PortState.MISSING_REQUIRED } },
                Severity.WARNING.takeIf { ports.any { it.state == PortState.UNKNOWN || it.state == PortState.NO_VALUE } },
            ).minByOrNull { it.ordinal }
        }

    /** The port a selection points at. */
    fun port(name: String, side: PortSide, workspace: Boolean): Port? = when {
        workspace && side == PortSide.IN -> workspaces
        side == PortSide.IN -> inputs
        else -> outputs
    }.firstOrNull { it.name == name }
}

data class TaskNode(
    override val id: String,
    val task: PipelineTask,
    val isFinally: Boolean,
    /** The Task / Pipeline the PipelineTask points at, null if unresolved or custom. */
    override val resolved: TektonResource?,
    override val inputs: List<Port>,
    override val outputs: List<Port>,
    override val workspaces: List<Port>,
    /** YAML order, used to break ties in the layout. */
    override val order: Int,
    /** Why the ref did not resolve, when the resolver says. */
    val why: Unresolved? = null,
    /** Task sources shadowed by the one [resolved] came from. */
    val alsoIn: List<String> = emptyList(),
    /** The name Tekton shows for this task's run, as far as known statically ([DisplayNames]). */
    val displayName: String? = null,
    override val issues: List<Finding> = emptyList(),
) : Node {
    override val title get() = displayName ?: task.name
    override val source get() = task.nameSource
    val isCustom get() = task.target is TaskTarget.Custom
    val isUnresolved get() = resolved == null && (task.target is TaskTarget.TaskByRef || task.target is TaskTarget.PipelineByRef)
    override val unresolved get() = isUnresolved
    override val pending get() = isUnresolved && why == Unresolved.Pending
    override val dashed get() = isUnresolved || isCustom
    override val marker get() = if (isFinally) Marker.FINALLY else Marker.DATA
    override val kindLabel get() = "PipelineTask"
    /** An embedded taskSpec is the PipelineTask itself; a PaC-inlined task lives in its own file. */
    override val definition: SourceRef?
        get() = resolved?.nameSource?.takeIf { (task.target as? TaskTarget.InlineTask)?.let { it.origin != null } ?: true }
    override val boxTitle get() = displayName?.let(ParamReplacements::shorten) ?: title
    override val subtitle get() = (if (displayName != null) task.name + " " else "") +
        (if (isCustom) task.target.display() else "→ " + task.target.display())
    override fun withOutputs(outputs: List<Port>) = copy(outputs = outputs)
}

data class PipelineParamsNode(override val outputs: List<Port>, override val source: SourceRef?) : Node {
    override val id get() = PARAMS
    override val title get() = "Pipeline params"
    override val kindLabel get() = "Pipeline"
    override val synthetic get() = true
    override val marker get() = Marker.PIPELINE
    override val outputValues get() = true
    override val placement get() = Placement.FIRST
    override fun visible(opts: ViewOptions) = opts.pipelineParams && outputs.isNotEmpty()
    override fun withOutputs(outputs: List<Port>) = copy(outputs = outputs)
}

data class PipelineResultsNode(override val inputs: List<Port>, override val source: SourceRef?) : Node {
    override val id get() = RESULTS
    override val title get() = "Pipeline results"
    override val kindLabel get() = "Pipeline"
    override val synthetic get() = true
    override val marker get() = Marker.PIPELINE
    override val placement get() = Placement.LAST
    override fun visible(opts: ViewOptions) = opts.pipelineResults && inputs.isNotEmpty()
    override fun withOutputs(outputs: List<Port>) = this
}

data class PipelineWorkspacesNode(override val outputs: List<Port>, override val source: SourceRef?) : Node {
    override val id get() = WORKSPACES
    override val title get() = "Pipeline workspaces"
    override val kindLabel get() = "Pipeline"
    override val synthetic get() = true
    override val marker get() = Marker.WORKSPACE
    override val outputsAreWorkspaces get() = true
    override val placement get() = Placement.FIRST
    /** After the params node in its column. */
    override val order get() = 100000
    override fun visible(opts: ViewOptions) = opts.workspaces && outputs.isNotEmpty()
    override fun withOutputs(outputs: List<Port>) = copy(outputs = outputs)
}

const val PARAMS = "\$params"
const val RESULTS = "\$results"
const val WORKSPACES = "\$workspaces"

/** port == null → the node header. */
data class PortRef(val node: String, val port: String?)

/** [TRIGGER]: header-to-header links of the EventListener view (design §8.4). */
enum class EdgeKind { RUN_AFTER, DATA, WHEN, PIPELINE_PARAM, PIPELINE_RESULT, WORKSPACE, TRIGGER }

data class Edge(val from: PortRef, val to: PortRef, val kind: EdgeKind, val expression: String?)

/** A pipeline's graph, or the EventListener view ([pipeline] is then the EventListener). */
data class PipelineGraph(val pipeline: TektonResource, val nodes: List<Node>, val edges: List<Edge>) {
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
    /** Params whose values may hold refs: `params`, `matrix.params`, `matrix.include[].params`. */
    private fun valueParams(pt: PipelineTask) = pt.params + (pt.matrix?.params ?: emptyList()) + (pt.matrix?.include ?: emptyList())

    /** [findings]: lint findings, shown on the task whose YAML holds them. */
    fun build(pipeline: Pipeline, resolver: TaskResolver, findings: List<Finding> = emptyList()): PipelineGraph {
        val issues = Findings.byNode(pipeline.allTasks.associate { it.name to listOf(it.source) }, findings)
        val edges = ArrayList<Edge>()
        val all = pipeline.allTasks
        val taskNames = all.map { it.name }.toSet()
        val replacements = ParamReplacements.pipeline(pipeline.params)

        // Which results are referenced anywhere (for UNUSED and for inferred ports of unresolved tasks).
        val referencedResults = LinkedHashMap<String, LinkedHashSet<String>>()
        fun scanRefs(text: String) {
            VarRefs.find(text).filterIsInstance<VarRef.TaskResult>().forEach {
                referencedResults.getOrPut(it.task) { LinkedHashSet() }.add(it.result)
            }
        }
        all.forEach { pt ->
            valueParams(pt).forEach { p -> p.value.strings().forEach { scanRefs(it.text) } }
            pt.whenExprs.forEach { w -> w.texts().forEach(::scanRefs) }
            (pt.target as? TaskTarget.InlineTask)?.spec?.texts?.forEach { scanRefs(it.text) }
        }
        pipeline.results.forEach { r -> r.value.strings().forEach { scanRefs(it.text) } }

        // `$(tasks.t.status)`/`reason` come from task t as a whole; `$(tasks.status)` from every non-finally task.
        val dagTasks = pipeline.tasks.map { it.name }
        fun statusSources(ref: VarRef.TaskStatus, self: String): List<PortRef> =
            (if (ref.task == null) dagTasks else listOf(ref.task).filter { it in taskNames }).filter { it != self }.map { PortRef(it, null) }

        fun addValueEdges(value: Value, to: PortRef) {
            for (s in value.strings()) {
                for (ref in VarRefs.find(s.text)) {
                    when (ref) {
                        is VarRef.Param -> edges += Edge(PortRef(PARAMS, ref.name), to, EdgeKind.PIPELINE_PARAM, s.text)
                        is VarRef.TaskResult -> if (ref.task in taskNames) {
                            val kind = if (to.node == RESULTS) EdgeKind.PIPELINE_RESULT else EdgeKind.DATA
                            edges += Edge(PortRef(ref.task, ref.result), to, kind, s.text)
                        }
                        is VarRef.TaskStatus -> statusSources(ref, to.node).forEach { edges += Edge(it, to, EdgeKind.DATA, s.text) }
                        else -> {}
                    }
                }
            }
        }

        val nodes = ArrayList<Node>()
        all.forEachIndexed { index, pt ->
            val isFinally = index >= pipeline.tasks.size
            val resolved: TektonResource? = when (val t = pt.target) {
                is TaskTarget.TaskByRef -> resolver.resolve(t.ref, false)
                is TaskTarget.InlineTask -> t.spec
                is TaskTarget.PipelineByRef -> resolver.resolve(t.ref, true)
                is TaskTarget.InlinePipeline -> t.spec
                else -> null
            }
            val declParams: List<ParamSpec>? = when (resolved) {
                is Task -> resolved.params
                is Pipeline -> resolved.params
                else -> null
            }
            val passed = pt.params.associateBy { it.name }
            val matrix = ((pt.matrix?.params ?: emptyList()) + (pt.matrix?.include ?: emptyList())).associateBy { it.name }
            val embedded = pt.target is TaskTarget.InlineTask || pt.target is TaskTarget.InlinePipeline
            val pipelineParams = pipeline.params.map { it.name }.toSet()
            // Params an embedded spec takes from the pipeline: Tekton propagates every pipeline param
            // the PipelineTask does not pass, and that value wins over the spec's own default.
            val propagatedParams = if (embedded) pipelineParams.filter { it !in passed && it !in matrix }.toSet() else emptySet()

            fun boundPort(p: ParamValue, type: ParamType?, state: PortState): Port {
                literalOf(p.value)?.let { return Port(p.name, type, state, it, p.value.display(), p.source) }
                val filled = derivedOf(p.value, replacements)
                return Port(p.name, type, state, filled?.let(ParamReplacements::shorten), p.value.display(), p.source,
                    derived = filled != null, filled = filled)
            }

            val inputs = ArrayList<Port>()
            if (declParams != null) {
                for (spec in declParams) {
                    val p = passed[spec.name]
                    val m = matrix[spec.name]
                    inputs += when {
                        m != null -> boundPort(m, spec.type, PortState.MATRIX)
                        p != null -> boundPort(p, spec.type, PortState.BOUND)
                        spec.name in propagatedParams -> Port(spec.name, spec.type, PortState.BOUND, null,
                            "\$(params.${spec.name}) (propagated)", spec.source)
                        spec.default != null -> Port(spec.name, spec.type, PortState.DEFAULTED, spec.default.display(),
                            spec.default.display(), spec.source)
                        else -> Port(spec.name, spec.type, PortState.MISSING_REQUIRED, null, null, pt.source)
                    }
                }
                val declared = declParams.map { it.name }.toSet()
                // Embedded specs receive undeclared params too (Tekton "propagated parameters").
                pt.params.filter { it.name !in declared }
                    .forEach { inputs += boundPort(it, null, if (embedded) PortState.BOUND else PortState.UNKNOWN) }
                matrix.values.filter { it.name !in declared }
                    .forEach { inputs += boundPort(it, null, if (embedded) PortState.MATRIX else PortState.UNKNOWN) }
            } else {
                pt.params.forEach { inputs += boundPort(it, null, PortState.BOUND) }
                matrix.values.forEach { inputs += boundPort(it, null, PortState.MATRIX) }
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
            // binding (Tekton "propagated workspaces"): those they declare, and those their steps
            // use through `$(workspaces.x.*)` without declaring them.
            val embeddedTask = embedded
            val inlineTexts = (pt.target as? TaskTarget.InlineTask)?.spec?.texts ?: emptyList()
            val usedWs = inlineTexts.flatMap { VarRefs.find(it.text) }.filterIsInstance<VarRef.Workspace>().map { it.name }
            val propagatedWs = if (embeddedTask && declWs != null) {
                ((declWs.map { it.name }) + usedWs).distinct()
                    .filter { n -> pt.workspaces.none { it.name == n } && pipeline.workspaces.any { it.name == n } }
                    .map { n -> WorkspaceBinding(n, n, null, declWs.firstOrNull { it.name == n }?.source ?: pt.source) }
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
                    .map { Port(it.name, null, if (embeddedTask) PortState.BOUND else PortState.UNKNOWN, it.workspace, it.workspace, it.source) } +
                    // Undeclared, so no order of their own: follow the pipeline's, which keeps their edges from crossing.
                    propagatedWs.filter { b -> declWs.none { it.name == b.name } }
                        .sortedBy { b -> pipeline.workspaces.indexOfFirst { it.name == b.workspace } }
                        .map { Port(it.name, null, PortState.BOUND, "${it.workspace} (propagated)", it.workspace, it.source) }
            } else {
                pt.workspaces.map { Port(it.name, null, PortState.BOUND, it.workspace, it.workspace, it.source) }
            }

            val ref = (pt.target as? TaskTarget.TaskByRef)?.ref ?: (pt.target as? TaskTarget.PipelineByRef)?.ref
            val why = if (resolved == null && ref != null) resolver.whyNot(ref, pt.target is TaskTarget.PipelineByRef) else null
            val alsoIn = if (resolved != null && ref != null) resolver.alsoIn(ref, pt.target is TaskTarget.PipelineByRef, resolved) else emptyList()
            nodes += TaskNode(pt.name, pt, isFinally, resolved, inputs, outputs, workspaces, index, why, alsoIn,
                DisplayNames.of(pt, pipeline.params), issues[pt.name]?.distinct() ?: emptyList())

            // Edges into this task.
            valueParams(pt).forEach { addValueEdges(it.value, PortRef(pt.name, it.name)) }
            inputs.filter { it.name in propagatedParams && it.expression?.endsWith("(propagated)") == true }.forEach {
                edges += Edge(PortRef(PARAMS, it.name), PortRef(pt.name, it.name), EdgeKind.PIPELINE_PARAM, it.expression)
            }
            // Refs inside an embedded taskSpec's steps: results create ordering (Tekton
            // PipelineTask.Deps), undeclared pipeline params are propagated.
            val inlineDeclared = (declParams ?: emptyList()).map { it.name }.toSet()
            for (t in inlineTexts) for (ref in VarRefs.find(t.text)) when (ref) {
                is VarRef.TaskResult -> if (ref.task in taskNames && ref.task != pt.name)
                    edges += Edge(PortRef(ref.task, ref.result), PortRef(pt.name, null), EdgeKind.DATA, t.text)
                is VarRef.Param -> if (ref.name !in inlineDeclared && ref.name in pipelineParams && ref.name !in passed)
                    edges += Edge(PortRef(PARAMS, ref.name), PortRef(pt.name, null), EdgeKind.PIPELINE_PARAM, t.text)
                is VarRef.TaskStatus -> statusSources(ref, pt.name).forEach { edges += Edge(it, PortRef(pt.name, null), EdgeKind.DATA, t.text) }
                else -> {}
            }
            pt.runAfter.filter { it in taskNames }.forEach {
                edges += Edge(PortRef(it, null), PortRef(pt.name, null), EdgeKind.RUN_AFTER, "runAfter: $it")
            }
            for (w in pt.whenExprs) {
                for (text in w.texts()) for (ref in VarRefs.find(text)) {
                    val from = when (ref) {
                        is VarRef.Param -> listOf(PortRef(PARAMS, ref.name))
                        is VarRef.TaskResult -> if (ref.task in taskNames) listOf(PortRef(ref.task, ref.result)) else emptyList()
                        is VarRef.TaskStatus -> statusSources(ref, pt.name)
                        else -> emptyList()
                    }
                    from.forEach { edges += Edge(it, PortRef(pt.name, null), EdgeKind.WHEN, w.display()) }
                }
            }
            (pt.workspaces + propagatedWs).forEach { b ->
                if (b.workspace != null) edges += Edge(PortRef(WORKSPACES, b.workspace), PortRef(pt.name, b.name), EdgeKind.WORKSPACE, b.workspace)
            }
        }

        // Pipeline params / results / workspaces nodes.
        val usedParams = edges.filter { it.from.node == PARAMS }.mapNotNull { it.from.port }.toSet()
        nodes.add(0, PipelineParamsNode(pipeline.params.map {
            // A value the PipelineRun passes comes from outside, like a filled-in value: "←" (design §8.1).
            Port(it.name, it.type, if (it.name in usedParams) PortState.BOUND else PortState.UNUSED,
                it.default?.display(), it.default?.display(), it.source, derived = it.fromRun)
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

    /**
     * The value with pipeline params filled in as Tekton does before the run (`replaceVariablesInPipelineTasks`,
     * `apply.go` 553-556, for every pipeline task's params), the references left shortened to `$(…)`;
     * null when no pipeline param got filled in.
     */
    private fun derivedOf(v: Value, r: ParamReplacements.Replacements): String? {
        val filled = ParamReplacements.apply(v, r)
        return if (filled == v) null else filled.display()
    }

    /**
     * The value to show inline: the text if it contains no param/result reference, else null. Other references
     * (workspaces, context) are shortened to `$(…)`, since they can be long.
     */
    private fun literalOf(v: Value): String? {
        val refs = v.strings().flatMap { VarRefs.find(it.text) }
        return if (refs.any { it is VarRef.Param || it is VarRef.TaskResult }) null else ParamReplacements.shorten(v.display())
    }
}
