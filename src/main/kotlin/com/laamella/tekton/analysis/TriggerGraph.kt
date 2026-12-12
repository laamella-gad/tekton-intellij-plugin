package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

/**
 * A node of the EventListener view (design §8.4): a header with a few text [lines] (what interceptors
 * check, selectors, the service account), then param ports. [column] is fixed by its kind. [issues] are
 * the lint findings located in the YAML this node stands for. A [passThrough] node (a binding, template
 * or run) shows each param as one row with a port on both sides: [inputs] and [outputs] are the same params.
 */
data class ElementNode(
    override val id: String,
    val kind: String,
    override val title: String,
    override val column: Int,
    override val order: Int,
    override val lines: List<String>,
    override val source: SourceRef?,
    /** The Pipeline/Task/Trigger/... this node stands for, when it resolved. */
    override val resolved: TektonResource? = null,
    override val unresolved: Boolean = false,
    override val issues: List<Finding> = emptyList(),
    override val inputs: List<Port> = emptyList(),
    override val outputs: List<Port> = emptyList(),
    override val passThrough: Boolean = false,
) : Node {
    override val subtitle get() = kind
    override val kindLabel get() = kind
    override val placement get() = Placement.FIXED
    /** A node with outputs that are not its inputs is where values start (bindings). */
    override val outputValues get() = !passThrough
    override fun withOutputs(outputs: List<Port>) = copy(outputs = outputs)
}

/**
 * Builds the EventListener view: EventListener → triggerGroups → Triggers → bindings → templates →
 * the runs in `resourcetemplates` → the Pipelines/Tasks they reference. A shared ref is one node.
 * Trigger resources are found by the listener's and its groups' `matchLabels` among [triggers].
 *
 * The same view starts at other trigger kinds (design §8.4):
 * - a Trigger: its own chain, bindings → template → runs → targets.
 * - a TriggerTemplate: template → runs → targets. Which bindings feed it is not known here, so its
 *   params keep their declared look (a default is shown, nothing is marked missing).
 * - a TriggerBinding or ClusterTriggerBinding: every trigger that uses it, each with its whole chain, so
 *   the template params show what all of that trigger's bindings give them. A binding entry without a
 *   `kind` means TriggerBinding (tektoncd-triggers pkg/apis/triggers/v1beta1/trigger_defaults.go:42-43,
 *   pkg/template/resource.go:85-93).
 *
 * Header edges show which element uses which; data edges between param ports show how a value
 * travels, as Triggers and Pipelines pass it (tektoncd-triggers):
 * - trigger → binding param: a Trigger's output ports are the event fields its bindings read
 *   (`$(body.x)`, `$(header.x)`, `$(extensions.x)`, `$(context.eventID)`: the event of pkg/template/event.go
 *   80-86, found as `findTektonExpressions` does, jsonpath.go:174-209), and the `extensions` its own core
 *   interceptors add ([Interceptors.extensions]); one that no binding reads is unused.
 * - binding → template param of the same name: `resolveBindingsToParams` (pkg/template/resource.go
 *   75-114) merges all bindings' params into one list; `applyEventValuesToParams` (pkg/template/event.go
 *   111-160) takes the template params' defaults and overwrites them by name.
 * - template param → run: `applyParamToResourceTemplate` (resource.go 135-153) replaces the text
 *   `$(tt.params.x)` anywhere in a resource template. A use in a run param's value links to that param,
 *   any other use (a name, a label, a script) to an input row of the run named by its place (`taskSpec.steps.0.script`),
 *   which passes nothing on.
 * - run param → Pipeline/Task param of the same name, as the PipelineRun/TaskRun passes it (tektoncd-pipeline
 *   `paramsFromPipelineRun`, pkg/reconciler/pipelinerun/resources/apply.go:131-150; `ApplyParameters`,
 *   pkg/reconciler/taskrun/resources/apply.go:395). A run param is a pass-through row, from that port to the target's.
 */
object TriggerGraphBuilder {
    private const val EL = 0
    private const val GROUP = 1
    private const val TRIGGER = 2
    private const val BINDING = 3
    private const val TEMPLATE = 4
    private const val RUN = 5
    private const val TARGET = 6

    fun build(el: EventListener, resolver: TaskResolver, triggers: List<Trigger>, findings: List<Finding>): PipelineGraph =
        build(el as TektonResource, resolver, triggers, emptyList(), findings)

    /**
     * The view of [root]: an EventListener, Trigger, TriggerTemplate, TriggerBinding or ClusterTriggerBinding.
     * [listeners] are searched for inline triggers that use a binding [root].
     */
    fun build(root: TektonResource, resolver: TaskResolver, triggers: List<Trigger>, listeners: List<EventListener>,
              findings: List<Finding>): PipelineGraph {
        val nodes = LinkedHashMap<String, ElementNode>()
        val spans = HashMap<String, MutableList<SourceRef>>()
        val edges = LinkedHashSet<Edge>()
        val runTemplate = HashMap<String, String>()
        var order = 0

        fun node(id: String, kind: String, title: String, column: Int, source: SourceRef?, lines: List<String> = emptyList(),
                 resolved: TektonResource? = null, unresolved: Boolean = false, span: List<SourceRef?> = emptyList(),
                 inputs: List<Port> = emptyList(), outputs: List<Port> = emptyList(), passThrough: Boolean = false): String {
            if (id !in nodes) nodes[id] = ElementNode(id, kind, title, column, order++, lines, source, resolved, unresolved,
                inputs = inputs, outputs = outputs, passThrough = passThrough)
            span.filterNotNull().forEach { spans.getOrPut(id) { ArrayList() } += it }
            return id
        }
        fun edge(from: String, to: String) { if (from != to) edges += Edge(PortRef(from, null), PortRef(to, null), EdgeKind.TRIGGER, null) }
        fun data(from: String, fromPort: String, to: String, toPort: String?, expression: String?) {
            edges += Edge(PortRef(from, fromPort), PortRef(to, toPort), EdgeKind.DATA, expression)
        }
        // States are set once all edges are known (a shared template or Pipeline gets values from several triggers).
        fun specPorts(params: List<ParamSpec>) = params.map { Port(it.name, it.type, PortState.BOUND, it.default?.display(), it.default?.display(), it.nameSource) }
        fun valuePorts(params: List<ParamValue>) = params.map { Port(it.name, null, PortState.BOUND, it.value.display(), it.value.display(), it.nameSource) }
        fun key(r: TektonResource) = "${r.kind}:${r.source.file}#${r.name}"
        fun selects(labels: Map<String, String>, match: Map<String, String>) = match.all { (k, v) -> labels[k] == v }
        fun interceptorLines(list: List<Interceptor>) = list.map(Interceptors::line)
        // The sink creates the resources with the trigger's own service account, if it names one (pkg/sink/sink.go:450, 597-610).
        fun triggerLines(ts: TriggerSpec) = interceptorLines(ts.interceptors) + listOfNotNull(ts.serviceAccountName?.let { "runs as $it" })

        fun paramsOf(r: TektonResource?): List<ParamSpec>? = when (r) {
            is Pipeline -> r.params
            is Task -> r.params
            else -> null
        }

        fun target(runId: String, ref: Ref?, wantPipeline: Boolean, inline: TektonResource?, at: SourceRef, passed: List<ParamValue>) {
            val kind = if (wantPipeline) "Pipeline" else "Task"
            val id = when {
                inline != null -> node("$runId/spec", kind, "(inline $kind)", TARGET, at, span = listOf(at),
                    inputs = specPorts(paramsOf(inline) ?: emptyList()))
                ref != null -> {
                    val r = resolver.resolve(ref, wantPipeline)
                    val name = ref.display()
                    // A name from trigger params ($(tt.params.x)) is only known when the event comes in.
                    val dynamic = ref is Ref.Local && "$(" in ref.name
                    node(if (r != null) key(r) else "$kind?$name", r?.kind ?: kind, r?.name ?: name, TARGET, r?.nameSource ?: ref.source,
                        resolved = r, unresolved = r == null && !dynamic, span = listOf(ref.source), inputs = specPorts(paramsOf(r) ?: emptyList()))
                }
                else -> return
            }
            edge(runId, id)
            // A run passes its params to the Pipeline/Task params of the same name.
            val declared = nodes[id]!!.inputs.map { it.name }.toSet()
            passed.filter { it.name in declared }.forEach { data(runId, it.name, id, it.name, it.value.display()) }
        }

        fun templateNode(from: List<String>, t: TriggerTemplate?, id: String, title: String, source: SourceRef?, span: List<SourceRef?>) {
            val fresh = id !in nodes
            val ports = specPorts(t?.params ?: emptyList())
            node(id, "TriggerTemplate", title, TEMPLATE, source, emptyList(), t, t == null, span, ports, ports, passThrough = true)
            from.forEach { b ->
                edge(b, id)
                // Binding params reach the template params of the same name.
                val declared = ports.map { it.name }.toSet()
                nodes[b]!!.outputs.filter { it.name in declared }.forEach { data(b, it.name, id, it.name, it.expression) }
            }
            if (!fresh || t == null) return
            t.templates.forEachIndexed { i, rt ->
                val r = rt.resource
                val runId = "$id/run$i"
                val passed = when (r) {
                    is PipelineRun -> r.params
                    is TaskRun -> r.params
                    else -> emptyList()
                }
                // $(tt.params.x) is replaced as text anywhere in the resource template.
                val declared = ports.map { it.name }.toSet()
                val paramValue = Regex("""^resourcetemplates\.$i\.spec\.params\.(\d+)\.value(\..*)?$""")
                val uses = ArrayList<Pair<String, Text>>()
                val links = ArrayList<Triple<String, String?, String>>()
                for (text in t.texts) if (text.path.startsWith("resourcetemplates.$i.")) for (m in Lint.TT_PARAM.findAll(text.text)) {
                    val name = m.groupValues[1]
                    if (name !in declared) continue
                    // A use in a run param's value feeds that param; any other use gets a row of its own, named by its place
                    // in the run (`taskSpec.steps.0.script`, `metadata.generateName`).
                    val to = paramValue.find(text.path)?.groupValues?.get(1)?.toInt()?.let { passed.getOrNull(it)?.name }
                        ?: text.path.removePrefix("resourcetemplates.$i.").removePrefix("spec.").also { row ->
                            if (uses.none { it.first == row }) uses += row to text
                        }
                    links += Triple(name, to, text.text)
                }
                // A run passes each param on to the Pipeline/Task param of the same name, so each is one row with a port on
                // both sides, like a template's. The other uses are input rows after them; they pass nothing on.
                val runPorts = valuePorts(passed)
                // A multi-line value (a script) is shown by its lines that use a param.
                val useRows = uses.map { (row, text) ->
                    val shown = text.text.lines().filter { Lint.TT_PARAM.containsMatchIn(it) }.joinToString(" ⏎ ") { it.trim() }
                    Port(row, null, PortState.BOUND, shown, shown, text.source)
                }
                node(runId, rt.kind ?: "?", r?.name ?: rt.kind ?: "(resource)", RUN, rt.source, span = listOf(rt.source),
                    inputs = runPorts + useRows, outputs = runPorts, passThrough = true)
                edge(id, runId)
                runTemplate[runId] = id
                links.forEach { (name, to, text) -> data(id, name, runId, to, text) }
                when (r) {
                    is PipelineRun -> target(runId, r.pipelineRef, true, r.pipelineSpec, r.pipelineRef?.source ?: rt.source, r.params)
                    is TaskRun -> target(runId, r.taskRef, false, r.taskSpec, r.taskRef?.source ?: rt.source, r.params)
                    else -> {}
                }
            }
        }

        fun template(from: List<String>, tpl: TemplateEntry?, owner: String) {
            if (tpl == null) return
            val t = tpl.spec ?: tpl.ref?.let { resolver.resolve(Ref.Local(it, "TriggerTemplate", tpl.refSource), false) as? TriggerTemplate }
            val id = when {
                tpl.spec != null -> "$owner/template"
                t != null -> key(t)
                else -> "TriggerTemplate?${tpl.ref}"
            }
            templateNode(from, t, id, t?.name?.takeIf { tpl.spec == null } ?: tpl.ref ?: "(inline template)",
                if (tpl.spec != null) tpl.source else t?.nameSource ?: tpl.refSource, listOf(tpl.source, t?.source?.takeIf { tpl.spec == null }))
        }

        /** A trigger's bindings and template; [id] is the trigger node. */
        fun body(id: String, ts: TriggerSpec) {
            val inline = ts.bindings.filter { it.ref == null }
            val bindingIds = ArrayList<String>()
            if (inline.isNotEmpty()) {
                val ports = inline.map { Port(it.name ?: "?", null, PortState.BOUND, it.value ?: "", it.value, it.source) }
                bindingIds += node("$id/bindings", "bindings", "(inline bindings)", BINDING, inline.first().source,
                    span = inline.map { it.source }, inputs = ports, outputs = ports, passThrough = true)
            }
            ts.bindings.filter { it.ref != null }.forEach { b ->
                val kind = b.kind ?: "TriggerBinding"
                val r = resolver.resolve(Ref.Local(b.ref!!, kind, b.refSource), false) as? TriggerBinding
                val ports = valuePorts(r?.params ?: emptyList())
                bindingIds += node(r?.let { key(it) } ?: "$kind?${b.ref}", kind, b.ref, BINDING, r?.nameSource ?: b.refSource,
                    resolved = r, unresolved = r == null, span = listOf(b.source, r?.source), inputs = ports, outputs = ports, passThrough = true)
            }
            bindingIds.forEach { edge(id, it) }
            // The event fields the bindings read, then the extensions the trigger's interceptors add that none reads.
            val fields = LinkedHashMap<String, Port>()
            for (b in bindingIds) for (p in nodes[b]!!.inputs) for (f in eventFields(p.expression ?: continue)) {
                fields.getOrPut(f) { Port(f, null, PortState.BOUND, null, "\$($f)", p.source) }
                data(id, f, b, p.name, p.expression)
            }
            for (k in ts.interceptors.flatMap(Interceptors::extensions)) {
                fields.getOrPut("extensions.$k") { Port("extensions.$k", null, PortState.UNUSED, null, "\$(extensions.$k)", null) }
            }
            nodes[id] = nodes[id]!!.copy(outputs = fields.values.toList())
            template(bindingIds.ifEmpty { listOf(id) }, ts.template, id)
        }

        fun trigger(from: String, el: EventListener, ts: TriggerSpec, index: Int) {
            val ref = ts.triggerRef
            if (ref != null) {
                val r = resolver.resolve(ref, false) as? Trigger
                if (r == null) {
                    edge(from, node("Trigger?${ref.name}", "Trigger", ref.name, TRIGGER, ref.source, unresolved = true, span = listOf(ts.source)))
                    return
                }
                val id = key(r)
                val fresh = id !in nodes
                edge(from, node(id, "Trigger", r.name, TRIGGER, r.nameSource, triggerLines(r.spec), r, false, listOf(ts.source, r.source)))
                if (fresh) body(id, r.spec)
                return
            }
            val id = "${key(el)}/trigger$index"
            edge(from, node(id, "Trigger", ts.name ?: "trigger ${index + 1}", TRIGGER, ts.nameSource, triggerLines(ts), span = listOf(ts.source)))
            body(id, ts)
        }

        fun resourceTrigger(from: String?, t: Trigger) {
            val id = key(t)
            val fresh = id !in nodes
            node(id, "Trigger", t.name, TRIGGER, t.nameSource, triggerLines(t.spec), t, false, listOf(t.source))
            from?.let { edge(it, id) }
            if (fresh) body(id, t.spec)
        }

        fun listener(el: EventListener) = node(key(el), "EventListener", el.name, EL, el.nameSource,
            el.matchLabels?.let { m -> listOf("selects " + m.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "all Triggers" }) } ?: emptyList(),
            el, false, listOf(el.source))

        // A template with nothing in front of it: its params' sources are unknown here.
        var standalone: String? = null
        when (root) {
            is EventListener -> {
                val el = root
                val rootId = listener(el)
                el.triggers.forEachIndexed { i, ts -> trigger(rootId, el, ts, i) }
                el.groups.forEach { g ->
                    val gid = node("${key(el)}/group:${g.name}", "triggerGroup", g.name, GROUP, g.source,
                        interceptorLines(g.interceptors) + ("selects " + g.matchLabels.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "all Triggers" }),
                        span = listOf(g.source))
                    edge(rootId, gid)
                    triggers.filter { selects(it.labels, g.matchLabels) }.forEach { resourceTrigger(gid, it) }
                }
                el.matchLabels?.let { m -> triggers.filter { selects(it.labels, m) }.forEach { resourceTrigger(rootId, it) } }
            }
            is Trigger -> resourceTrigger(null, root)
            is TriggerTemplate -> {
                standalone = key(root)
                templateNode(emptyList(), root, key(root), root.name, root.nameSource, listOf(root.source))
            }
            is TriggerBinding -> {
                // A binding entry without a kind means TriggerBinding (trigger_defaults.go:42-43, resource.go:85-93).
                fun uses(ts: TriggerSpec) = ts.bindings.any { it.ref == root.name && (it.kind ?: "TriggerBinding") == root.kind }
                triggers.filter { uses(it.spec) }.forEach { resourceTrigger(null, it) }
                listeners.forEach { el ->
                    el.triggers.forEachIndexed { i, ts -> if (ts.triggerRef == null && uses(ts)) trigger(listener(el), el, ts, i) }
                }
                // Unused, or its users resolve the name to another binding of the same name.
                val ports = valuePorts(root.params)
                node(key(root), root.kind, root.name, BINDING, root.nameSource, resolved = root, span = listOf(root.source),
                    inputs = ports, outputs = ports, passThrough = true)
            }
            else -> {}
        }

        val byNode = Findings.byNode(spans, findings)

        // Drop empty columns (no triggerGroups, no runs, ...).
        val used = nodes.values.map { it.column }.toSortedSet().withIndex().associate { it.value to it.index }
        // Values that are known before an event arrives, in column order: binding → template → run → Pipeline/Task.
        // [raw] holds the full text, with what only the event decides still in it as `$(…)` expressions.
        val raw = HashMap<Pair<String, String>, String>()
        val incoming = edges.filter { it.kind == EdgeKind.DATA && it.from.port != null && it.to.port != null }.groupBy { it.to.node to it.to.port!! }
        fun fromEdges(id: String, p: Port): String? =
            incoming[id to p.name]?.map { raw[it.from.node to it.from.port!!] }?.distinct()?.singleOrNull()
        val filled = HashMap<String, List<Port>>()
        val dataOut = edges.filter { it.kind == EdgeKind.DATA && it.from.port != null }.map { it.from.node to it.from.port!! }.toSet()
        // A param the next node does not declare: Triggers keeps a binding's extra params (event.go 119-160) but only
        // replaces what the template names; Pipelines ignores a run's extra params ("Extra Parameters are allowed",
        // pipeline pkg/reconciler/pipelinerun/resources/validate_params.go:55; taskrun/validate_taskrun.go:85).
        // Only known when that node resolved.
        fun undeclared(n: ElementNode, ports: List<Port>, next: Int): List<Port> {
            val declares = edges.any { e ->
                e.kind == EdgeKind.TRIGGER && e.from.node == n.id && nodes[e.to.node]?.let { it.column == next && !it.unresolved } == true
            }
            return if (!declares) ports else ports.map { p -> if ((n.id to p.name) in dataOut) p else p.copy(state = PortState.UNKNOWN) }
        }
        for (n in nodes.values.sortedBy { it.column }) {
            val inputs = when (n.column) {
                // A binding value is used as written, except for its `$(...)` event expressions (event.go 129-147).
                BINDING -> {
                    n.outputs.forEach { p -> p.expression?.let { raw[n.id to p.name] = it } }
                    undeclared(n, n.outputs, TEMPLATE)
                }
                // Binding values by name over the defaults (event.go 111-160); `p.expression` is the default.
                TEMPLATE, TARGET -> if (n.id == standalone) n.inputs.onEach { p -> p.expression?.let { raw[n.id to p.name] = it } }
                else n.inputs.map { p ->
                    val bound = (n.id to p.name) in incoming
                    val v = if (bound) fromEdges(n.id, p) else p.expression
                    v?.let { raw[n.id to p.name] = it }
                    val state = when {
                        bound -> PortState.BOUND
                        p.expression != null -> PortState.DEFAULTED
                        n.column == TEMPLATE -> PortState.NO_VALUE
                        else -> PortState.MISSING_REQUIRED
                    }
                    // A bound value arrives over the edge ("←"); a default is written here ("=").
                    p.copy(state = state, literal = v?.let { if (bound) ParamReplacements.shorten(it) else it }, derived = bound && v != null,
                        filled = v.takeIf { bound })
                }
                // `$(tt.params.x)` replaced as text (resource.go 135-153); a param without a value stays as written (sink.go 443-445).
                RUN -> {
                    val tpl = runTemplate[n.id]
                    n.inputs.map { p ->
                        val written = p.expression ?: return@map p
                        val v = Lint.TT_PARAM.replace(written) { m -> tpl?.let { raw[it to m.groupValues[1]] } ?: m.value }
                        raw[n.id to p.name] = v
                        if (v == written) p.copy(literal = ParamReplacements.shorten(v))
                        else p.copy(literal = ParamReplacements.shorten(v), derived = true, filled = v)
                    }.let { ps ->
                        // Only the run's params pass on; a use row is never "not declared" by the target.
                        val passing = n.outputs.map { it.name }.toSet()
                        val checked = undeclared(n, ps.filter { it.name in passing }, TARGET).associateBy { it.name }
                        ps.map { checked[it.name] ?: it }
                    }
                }
                else -> continue
            }
            filled[n.id] = inputs
        }
        val out = nodes.values.map { n ->
            val inputs = filled[n.id] ?: n.inputs
            n.copy(column = used[n.column]!!, issues = byNode[n.id]?.distinct() ?: emptyList(), inputs = inputs,
                outputs = if (n.passThrough) n.outputs.map { o -> passedOn(inputs.first { it.name == o.name }) } else n.outputs)
        }
        return PipelineGraph(root, out, edges.toList())
    }

    /**
     * A pass-through row's output: a defaulted param still passes its default on (event.go 111-160
     * puts the binding values over the defaults), so that output is bound. Other states stay as they are.
     */
    private fun passedOn(p: Port): Port = if (p.state == PortState.DEFAULTED) p.copy(state = PortState.BOUND) else p

    private val EVENT_ROOTS = setOf("header", "body", "extensions", "context")

    /**
     * The event fields [value] reads, as `findTektonExpressions` finds them (tektoncd-triggers
     * pkg/template/jsonpath.go:174-209): each `$(` up to its first unbalanced `)`, a header name made
     * canonical. Only expressions on the event's parts (pkg/template/event.go:80-86) count.
     */
    fun eventFields(value: String): List<String> {
        val out = ArrayList<String>()
        for (e in value.split("$(").drop(1)) {
            var depth = 0
            for ((i, ch) in e.withIndex()) {
                if (ch == '(') depth++
                if (ch != ')' || --depth >= 0) continue
                var raw = e.substring(0, i)
                if (raw.startsWith("header.")) raw = "header." + canonicalHeader(raw.removePrefix("header."))
                if (raw.substringBefore('.').substringBefore('[') in EVENT_ROOTS && raw !in out) out += raw
                break
            }
        }
        return out
    }

    /** Go's `textproto.CanonicalMIMEHeaderKey`: unchanged if not a valid token, else `X-Github-Event` style. */
    private fun canonicalHeader(s: String): String {
        if (s.any { !(it.isLetterOrDigit() && it.code < 128) && it !in "!#$%&'*+-.^_`|~" }) return s
        val b = StringBuilder()
        var upper = true
        for (c in s) {
            b.append(if (upper) c.uppercaseChar() else c.lowercaseChar())
            upper = c == '-'
        }
        return b.toString()
    }
}
