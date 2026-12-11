package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

/**
 * A node of the EventListener view (design §8.4): a header with a few text [lines] (interceptors,
 * inline bindings, template params), no ports. [column] is fixed by its kind. [issues] are the lint
 * findings located in the YAML this node stands for.
 */
data class ElementNode(
    override val id: String,
    val kind: String,
    override val title: String,
    val column: Int,
    val order: Int,
    val lines: List<String>,
    override val source: SourceRef?,
    /** The Pipeline/Task/Trigger/... this node stands for, when it resolved. */
    val resolved: TektonResource? = null,
    val unresolved: Boolean = false,
    val issues: List<Finding> = emptyList(),
) : Node {
    /** The worst severity among [issues]. */
    val severity: Severity? get() = issues.minByOrNull { it.severity.ordinal }?.severity
}

/**
 * Builds the EventListener view: EventListener → triggerGroups → Triggers → bindings → templates →
 * the runs in `resourcetemplates` → the Pipelines/Tasks they reference. A shared ref is one node.
 * Trigger resources are found by the listener's and its groups' `matchLabels` among [triggers].
 */
object TriggerGraphBuilder {
    private const val EL = 0
    private const val GROUP = 1
    private const val TRIGGER = 2
    private const val BINDING = 3
    private const val TEMPLATE = 4
    private const val RUN = 5
    private const val TARGET = 6

    fun build(el: EventListener, resolver: TaskResolver, triggers: List<Trigger>, findings: List<Finding>): PipelineGraph {
        val nodes = LinkedHashMap<String, ElementNode>()
        val spans = HashMap<String, MutableList<SourceRef>>()
        val edges = LinkedHashSet<Edge>()
        var order = 0

        fun node(id: String, kind: String, title: String, column: Int, source: SourceRef?, lines: List<String> = emptyList(),
                 resolved: TektonResource? = null, unresolved: Boolean = false, span: List<SourceRef?> = emptyList()): String {
            if (id !in nodes) nodes[id] = ElementNode(id, kind, title, column, order++, lines, source, resolved, unresolved)
            span.filterNotNull().forEach { spans.getOrPut(id) { ArrayList() } += it }
            return id
        }
        fun edge(from: String, to: String) { if (from != to) edges += Edge(PortRef(from, null), PortRef(to, null), EdgeKind.TRIGGER, null) }
        fun key(r: TektonResource) = "${r.kind}:${r.source.file}#${r.name}"
        fun selects(labels: Map<String, String>, match: Map<String, String>) = match.all { (k, v) -> labels[k] == v }
        fun interceptorLines(list: List<Interceptor>) = list.map { "interceptor " + it.label + (it.name?.let { n -> " ($n)" } ?: "") }

        fun target(runId: String, ref: Ref?, wantPipeline: Boolean, inline: TektonResource?, at: SourceRef) {
            val kind = if (wantPipeline) "Pipeline" else "Task"
            when {
                inline != null -> edge(runId, node("$runId/spec", kind, "(inline $kind)", TARGET, at, span = listOf(at)))
                ref != null -> {
                    val r = resolver.resolve(ref, wantPipeline)
                    val name = ref.display()
                    // A name from trigger params ($(tt.params.x)) is only known when the event comes in.
                    val dynamic = ref is Ref.Local && "$(" in ref.name
                    val id = if (r != null) key(r) else "$kind?$name"
                    edge(runId, node(id, r?.kind ?: kind, r?.name ?: name, TARGET, r?.nameSource ?: ref.source,
                        resolved = r, unresolved = r == null && !dynamic, span = listOf(ref.source)))
                }
            }
        }

        fun template(from: String, tpl: TemplateEntry?, owner: String) {
            if (tpl == null) return
            val t = tpl.spec ?: tpl.ref?.let { resolver.resolve(Ref.Local(it, "TriggerTemplate", tpl.refSource), false) as? TriggerTemplate }
            val id = when {
                tpl.spec != null -> "$owner/template"
                t != null -> key(t)
                else -> "TriggerTemplate?${tpl.ref}"
            }
            val lines = t?.params?.takeIf { it.isNotEmpty() }?.let { ps -> listOf("params " + ps.joinToString(", ") { it.name }) } ?: emptyList()
            node(id, "TriggerTemplate", t?.name?.takeIf { tpl.spec == null } ?: tpl.ref ?: "(inline template)", TEMPLATE,
                if (tpl.spec != null) tpl.source else t?.nameSource ?: tpl.refSource, lines, t, t == null,
                listOf(tpl.source, t?.source?.takeIf { tpl.spec == null }))
            edge(from, id)
            t?.templates?.forEachIndexed { i, rt ->
                val r = rt.resource
                val runId = "$id/run$i"
                node(runId, rt.kind ?: "?", r?.name ?: rt.kind ?: "(resource)", RUN, rt.source, span = listOf(rt.source))
                edge(id, runId)
                when (r) {
                    is PipelineRun -> target(runId, r.pipelineRef, true, r.pipelineSpec, r.pipelineRef?.source ?: rt.source)
                    is TaskRun -> target(runId, r.taskRef, false, r.taskSpec, r.taskRef?.source ?: rt.source)
                    else -> {}
                }
            }
        }

        /** A trigger's bindings and template; [id] is the trigger node. */
        fun body(id: String, ts: TriggerSpec) {
            val inline = ts.bindings.filter { it.ref == null }
            val bindingIds = ArrayList<String>()
            if (inline.isNotEmpty()) {
                bindingIds += node("$id/bindings", "bindings", "(inline bindings)", BINDING, inline.first().source,
                    inline.map { (it.name ?: "?") + " = " + (it.value ?: "") }, span = inline.map { it.source })
            }
            ts.bindings.filter { it.ref != null }.forEach { b ->
                val kind = b.kind ?: "TriggerBinding"
                val r = resolver.resolve(Ref.Local(b.ref!!, kind, b.refSource), false) as? TriggerBinding
                val lines = r?.params?.map { it.name + " = " + it.value.strings().joinToString(", ") { v -> v.text } } ?: emptyList()
                bindingIds += node(r?.let { key(it) } ?: "$kind?${b.ref}", kind, b.ref, BINDING, r?.nameSource ?: b.refSource, lines,
                    r, r == null, listOf(b.source, r?.source))
            }
            bindingIds.forEach { edge(id, it) }
            val from = bindingIds.ifEmpty { listOf(id) }
            from.forEach { template(it, ts.template, id) }
        }

        fun trigger(from: String, ts: TriggerSpec, index: Int) {
            val ref = ts.triggerRef
            if (ref != null) {
                val r = resolver.resolve(ref, false) as? Trigger
                if (r == null) {
                    edge(from, node("Trigger?${ref.name}", "Trigger", ref.name, TRIGGER, ref.source, unresolved = true, span = listOf(ts.source)))
                    return
                }
                val id = key(r)
                val fresh = id !in nodes
                edge(from, node(id, "Trigger", r.name, TRIGGER, r.nameSource, interceptorLines(r.spec.interceptors), r, false, listOf(ts.source, r.source)))
                if (fresh) body(id, r.spec)
                return
            }
            val id = "${key(el)}/trigger$index"
            edge(from, node(id, "Trigger", ts.name ?: "trigger ${index + 1}", TRIGGER, ts.nameSource, interceptorLines(ts.interceptors), span = listOf(ts.source)))
            body(id, ts)
        }

        fun resourceTrigger(from: String, t: Trigger) {
            val id = key(t)
            val fresh = id !in nodes
            edge(from, node(id, "Trigger", t.name, TRIGGER, t.nameSource, interceptorLines(t.spec.interceptors), t, false, listOf(t.source)))
            if (fresh) body(id, t.spec)
        }

        val root = node(key(el), "EventListener", el.name, EL, el.nameSource,
            el.matchLabels?.let { m -> listOf("selects " + m.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "all Triggers" }) } ?: emptyList(),
            el, false, listOf(el.source))
        el.triggers.forEachIndexed { i, ts -> trigger(root, ts, i) }
        el.groups.forEach { g ->
            val gid = node("${key(el)}/group:${g.name}", "triggerGroup", g.name, GROUP, g.source,
                interceptorLines(g.interceptors) + ("selects " + g.matchLabels.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "all Triggers" }),
                span = listOf(g.source))
            edge(root, gid)
            triggers.filter { selects(it.labels, g.matchLabels) }.forEach { resourceTrigger(gid, it) }
        }
        el.matchLabels?.let { m -> triggers.filter { selects(it.labels, m) }.forEach { resourceTrigger(root, it) } }

        // Each finding goes to the node with the smallest YAML span around it.
        val byNode = HashMap<String, MutableList<Finding>>()
        for (f in findings) {
            var best: String? = null
            var size = Int.MAX_VALUE
            for ((id, ss) in spans) for (s in ss) {
                if (s.file == f.source.file && s.startOffset <= f.source.startOffset && f.source.endOffset <= s.endOffset && s.endOffset - s.startOffset < size) {
                    best = id; size = s.endOffset - s.startOffset
                }
            }
            best?.let { byNode.getOrPut(it) { ArrayList() } += f }
        }

        // Drop empty columns (no triggerGroups, no runs, ...).
        val used = nodes.values.map { it.column }.toSortedSet().withIndex().associate { it.value to it.index }
        val out = nodes.values.map { n -> n.copy(column = used[n.column]!!, issues = byNode[n.id]?.distinct() ?: emptyList()) }
        return PipelineGraph(el, out, edges.toList())
    }
}
