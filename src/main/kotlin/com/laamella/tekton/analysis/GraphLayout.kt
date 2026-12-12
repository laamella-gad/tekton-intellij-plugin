package com.laamella.tekton.analysis

/** View toggles of the graph (design §8.1). */
data class ViewOptions(
    val pipelineParams: Boolean = true,
    val pipelineResults: Boolean = false,
    val workspaces: Boolean = false,
    val literals: Boolean = true,
    val collapse: Boolean = false,
)

/** Sizes in unscaled pixels; the painter applies HiDPI scale and zoom. */
data class Metrics(
    val header: Int = 40,
    val row: Int = 22,
    val wsLabel: Int = 18,
    val bottomPad: Int = 8,
    val columnGap: Int = 80,
    val nodeGap: Int = 28,
    val margin: Int = 24,
    val minNodeWidth: Int = 150,
    val portPad: Int = 12,
    val literalMax: Int = 24,
    val dummyHeight: Int = 14,
)

fun interface TextMeasure {
    fun width(text: String, bold: Boolean): Int
}

enum class PortSide { IN, OUT }

data class PortBox(val port: Port, val side: PortSide, val workspace: Boolean,
                   val anchorX: Int, val anchorY: Int, val rowTop: Int, val label: String, val value: String?)

data class NodeBox(val node: Node, val column: Int, val x: Int, val y: Int, val w: Int, val h: Int, val ports: List<PortBox>,
                   val wsLabelY: Int?) {
    fun contains(px: Int, py: Int) = px in x..(x + w) && py in y..(y + h)
}

data class Point(val x: Int, val y: Int)

/** A drawn edge; [edges] holds more than one edge when collapsed nodes merge parallel edges. */
data class EdgeRoute(val edges: List<Edge>, val points: List<Point>) {
    val kind get() = edges.first().kind
}

data class Rect(val x: Int, val y: Int, val w: Int, val h: Int)

data class GraphLayout(val nodes: List<NodeBox>, val edges: List<EdgeRoute>, val width: Int, val height: Int,
                       val finallyBand: Rect?, val metrics: Metrics) {
    fun nodeAt(x: Int, y: Int) = nodes.lastOrNull { it.contains(x, y) }

    /**
     * This layout with nodes moved by the user ([offsets] by node id, in layout units). Offsets of
     * nodes that are not in the layout are ignored. A moved node is painted on top; edges keep their
     * waypoints only while both ends moved by the same amount, otherwise they run directly between
     * the ports. The finally band grows to keep covering moved finally tasks.
     */
    fun moved(offsets: Map<String, Point>): GraphLayout {
        val off = offsets.filter { (id, o) -> (o.x != 0 || o.y != 0) && nodes.any { it.node.id == id } }
        if (off.isEmpty()) return this
        fun of(id: String) = off[id] ?: Point(0, 0)
        val boxes = nodes.map { b ->
            val o = off[b.node.id] ?: return@map b
            b.copy(x = b.x + o.x, y = b.y + o.y, wsLabelY = b.wsLabelY?.let { it + o.y },
                ports = b.ports.map { it.copy(anchorX = it.anchorX + o.x, anchorY = it.anchorY + o.y, rowTop = it.rowTop + o.y) })
        }.sortedBy { it.node.id in off }
        val routes = edges.map { r ->
            val a = of(r.edges.first().from.node)
            val b = of(r.edges.first().to.node)
            if (a == Point(0, 0) && b == Point(0, 0)) return@map r
            val start = r.points.first().let { Point(it.x + a.x, it.y + a.y) }
            val end = r.points.last().let { Point(it.x + b.x, it.y + b.y) }
            val mids = if (a == b) r.points.subList(1, r.points.size - 1).map { Point(it.x + a.x, it.y + a.y) } else emptyList()
            r.copy(points = listOf(start) + mids + end)
        }
        val band = finallyBand?.let { band ->
            val fin = boxes.filter { (it.node as? TaskNode)?.isFinally == true }
            if (fin.isEmpty()) band else {
                val x1 = minOf(band.x, fin.minOf { it.x } - 14)
                val y1 = minOf(band.y, fin.minOf { it.y } - 24)
                val x2 = maxOf(band.x + band.w, fin.maxOf { it.x + it.w } + 14)
                val y2 = maxOf(band.y + band.h, fin.maxOf { it.y + it.h } + 14)
                Rect(x1, y1, x2 - x1, y2 - y1)
            }
        }
        val w = maxOf(width, boxes.maxOf { it.x + it.w } + metrics.margin, band?.let { it.x + it.w + metrics.margin } ?: 0)
        val h = maxOf(height, boxes.maxOf { it.y + it.h } + metrics.margin, band?.let { it.y + it.h + 6 } ?: 0)
        return copy(nodes = boxes, edges = routes, width = w, height = h, finallyBand = band)
    }
    fun portAt(x: Int, y: Int): Pair<NodeBox, PortBox>? {
        val n = nodeAt(x, y) ?: return null
        val p = n.ports.firstOrNull { y >= it.rowTop && y < it.rowTop + metrics.row &&
            (if (it.side == PortSide.IN) x < n.x + n.w / 2 else x >= n.x + n.w / 2 || it.workspace) }
        return p?.let { n to it }
    }
}

/**
 * Simple Sugiyama-style layered layout (design §8.1): longest-path layers, virtual waypoints on
 * long edges, barycenter ordering over port positions with YAML-order tie breaks, cubic edges
 * through the waypoints. Toolkit independent: produces coordinates only.
 */
object GraphLayouter {

    private sealed interface Item { val column: Int; val order: Int }
    private class NodeItem(val node: Node, override val column: Int, override val order: Int) : Item
    private class Dummy(override val column: Int, override val order: Int) : Item

    fun layout(original: PipelineGraph, opts: ViewOptions, measure: TextMeasure, m: Metrics = Metrics()): GraphLayout {
        val graph = untangle(original)
        // 1. Visible nodes and edges.
        val visible = graph.nodes.filter { n ->
            when (n) {
                is TaskNode -> true
                is PipelineParamsNode -> opts.pipelineParams && n.outputs.isNotEmpty()
                is PipelineResultsNode -> opts.pipelineResults && n.inputs.isNotEmpty()
                is PipelineWorkspacesNode -> opts.workspaces && n.outputs.isNotEmpty()
                is ElementNode -> true
            }
        }
        val ids = visible.map { it.id }.toSet()
        val edges = graph.edges.filter { e ->
            e.from.node in ids && e.to.node in ids && (e.kind != EdgeKind.WORKSPACE || opts.workspaces)
        }

        // 2. Columns.
        val stages = graph.stages()
        val hasSources = visible.any { it is PipelineParamsNode || it is PipelineWorkspacesNode }
        val shift = if (hasSources) 1 else 0
        val column = HashMap<String, Int>()
        stages.forEachIndexed { i, s -> s.forEach { column[it.id] = i + shift } }
        visible.filterIsInstance<PipelineParamsNode>().forEach { column[it.id] = 0 }
        visible.filterIsInstance<PipelineWorkspacesNode>().forEach { column[it.id] = 0 }
        visible.filterIsInstance<ElementNode>().forEach { column[it.id] = it.column }
        val lastTaskCol = stages.size - 1 + shift
        visible.filterIsInstance<PipelineResultsNode>().forEach { column[it.id] = lastTaskCol + 1 }
        val columnCount = (column.values.maxOrNull() ?: 0) + 1

        // 3. Node sizes (independent of position).
        val sizes = visible.associate { it.id to size(it, opts, measure, m) }

        // 4. Items per column, with virtual waypoints for long edges.
        val columns = List(columnCount) { ArrayList<Item>() }
        val itemOf = HashMap<String, NodeItem>()
        visible.forEachIndexed { i, n ->
            val order = (n as? TaskNode)?.order ?: (n as? ElementNode)?.order ?: (if (n is PipelineWorkspacesNode) 100000 else -1)
            val it = NodeItem(n, column[n.id]!!, if (order < 0) i else order)
            itemOf[n.id] = it
            columns[it.column] += it
        }
        val routes = mergeForCollapse(edges, opts.collapse)
        val waypoints = HashMap<List<Edge>, List<Dummy>>()
        for (r in routes) {
            val c1 = column[r.first().from.node]!!
            val c2 = column[r.first().to.node]!!
            if (c2 - c1 > 1) {
                val src = itemOf[r.first().from.node]!!
                val ds = (c1 + 1 until c2).map { c -> Dummy(c, src.order).also { columns[c] += it } }
                waypoints[r] = ds
            }
        }

        // Edges between consecutive items, for the barycenter sweeps.
        data class Link(val a: Item, val aPort: String?, val aIsOut: Boolean, val b: Item, val bPort: String?, val bIsWs: Boolean)
        val links = ArrayList<Link>()
        for (r in routes) {
            val e = r.first()
            val chain: List<Item> = listOf(itemOf[e.from.node]!!) + (waypoints[r] ?: emptyList()) + itemOf[e.to.node]!!
            for (k in 0 until chain.size - 1) {
                links += Link(chain[k], if (k == 0) e.from.port else null, true,
                    chain[k + 1], if (k + 1 == chain.size - 1) e.to.port else null, e.kind == EdgeKind.WORKSPACE)
            }
        }

        // Initial order: YAML order.
        columns.forEach { col -> col.sortBy { it.order } }

        val y = HashMap<Item, Int>()
        fun itemHeight(it: Item) = when (it) {
            is NodeItem -> sizes[it.node.id]!!.second
            is Dummy -> m.dummyHeight
        }
        fun pack() {
            for (col in columns) {
                var cy = m.margin
                for (it in col) { y[it] = cy; cy += itemHeight(it) + m.nodeGap }
            }
        }
        fun portY(it: Item, port: String?, out: Boolean, ws: Boolean): Double {
            val top = y[it]!!
            if (it is Dummy || port == null || opts.collapse) return top + (if (it is Dummy) m.dummyHeight else m.header) / 2.0
            val n = (it as NodeItem).node
            val idx = portRowIndex(n, port, out, ws, opts)
            return top + (if (idx < 0) m.header / 2.0 else m.header + idx * m.row + m.row / 2.0)
        }

        pack()
        repeat(4) { sweep ->
            val leftToRight = sweep % 2 == 0
            val order = if (leftToRight) (1 until columnCount) else (columnCount - 2 downTo 0)
            for (c in order) {
                val bary = HashMap<Item, Double>()
                for (it in columns[c]) {
                    val ys = if (leftToRight) links.filter { l -> l.b === it }.map { l -> portY(l.a, l.aPort, true, false) }
                    else links.filter { l -> l.a === it }.map { l -> portY(l.b, l.bPort, false, l.bIsWs) }
                    if (ys.isNotEmpty()) bary[it] = ys.average()
                }
                // Items without neighbours keep their current position as barycenter.
                val current = columns[c].associateWith { (y[it]!! + itemHeight(it) / 2.0) }
                columns[c].sortWith(compareBy<Item>({ bary[it] ?: current[it]!! }, { it.order }))
                var cy = m.margin
                for (it in columns[c]) { y[it] = cy; cy += itemHeight(it) + m.nodeGap }
            }
        }

        // 5. Coordinates: column x from widest node.
        val colWidth = IntArray(columnCount) { c ->
            columns[c].filterIsInstance<NodeItem>().maxOfOrNull { sizes[it.node.id]!!.first } ?: 40
        }
        val colX = IntArray(columnCount)
        var cx = m.margin
        for (c in 0 until columnCount) { colX[c] = cx; cx += colWidth[c] + m.columnGap }
        val width = cx - m.columnGap + m.margin

        val boxes = HashMap<String, NodeBox>()
        for (c in 0 until columnCount) for (it in columns[c]) if (it is NodeItem) {
            val (w, h) = sizes[it.node.id]!!
            boxes[it.node.id] = box(it.node, c, colX[c], y[it]!!, colWidth[c].coerceAtLeast(w), h, opts, measure, m)
        }
        val height = (columns.flatten().maxOfOrNull { y[it]!! + itemHeight(it) } ?: 0) + m.margin

        // 6. Edge routes.
        val out = routes.mapNotNull { r ->
            val e = r.first()
            val a = boxes[e.from.node] ?: return@mapNotNull null
            val b = boxes[e.to.node] ?: return@mapNotNull null
            val ws = e.kind == EdgeKind.WORKSPACE
            val start = anchor(a, e.from.port, PortSide.OUT, ws, opts) ?: Point(a.x + a.w, a.y + m.header / 2)
            val end = anchor(b, e.to.port, PortSide.IN, ws, opts) ?: Point(b.x, b.y + m.header / 2)
            val mids = (waypoints[r] ?: emptyList()).map { d -> Point(colX[d.column] + colWidth[d.column] / 2, y[d]!! + m.dummyHeight / 2) }
            EdgeRoute(r, listOf(start) + mids + end)
        }

        val finCol = if (stages.isNotEmpty() && stages.last().any { it.isFinally }) lastTaskCol else -1
        val band = if (finCol >= 0) Rect(colX[finCol] - 14, 6, colWidth[finCol] + 28, height - 12) else null

        return GraphLayout(boxes.values.sortedBy { it.column }, out, width, height, band, m)
    }

    /**
     * Reorders the connected result ports of each task to follow the order of the input ports
     * they feed, so two edges between the same pair of nodes do not cross just because the tasks
     * list them differently. Inputs keep their declared order (tasks order params for clarity);
     * unconnected ports keep their declared slots. Pipeline params follow the inputs they feed in
     * the same way, and pipeline workspaces the task workspace rows they are bound to.
     */
    internal fun untangle(graph: PipelineGraph): PipelineGraph {
        val nodeIndex = graph.nodes.withIndex().associate { it.value.id to it.index }
        val inIndex = graph.nodes.associate { n -> n.id to inputsOf(n).withIndex().associate { it.value.name to it.index } }
        val wsIndex = graph.nodes.associate { n -> n.id to ((n as? TaskNode)?.workspaces ?: emptyList()).withIndex().associate { it.value.name to it.index } }
        fun reorder(id: String, ports: List<Port>, workspaces: Boolean): List<Port> {
            val index = if (workspaces) wsIndex else inIndex
            val keys = ports.associate { p ->
                p.name to graph.edges.filter { it.from.node == id && it.from.port == p.name && (it.kind == EdgeKind.WORKSPACE) == workspaces }
                    .mapNotNull { e ->
                        val n = nodeIndex[e.to.node] ?: return@mapNotNull null
                        n * 100_000 + (index[e.to.node]?.get(e.to.port) ?: 0)
                    }.minOrNull()
            }
            val slots = ports.indices.filter { keys[ports[it].name] != null }
            if (slots.size < 2) return ports
            val sorted = slots.map { ports[it] }.sortedBy { keys[it.name] }
            val out = ports.toMutableList()
            slots.forEachIndexed { i, slot -> out[slot] = sorted[i] }
            return out
        }
        return graph.copy(nodes = graph.nodes.map { n ->
            when (n) {
                is TaskNode -> n.copy(outputs = reorder(n.id, n.outputs, workspaces = false))
                is PipelineParamsNode -> n.copy(outputs = reorder(n.id, n.outputs, workspaces = false))
                is PipelineWorkspacesNode -> n.copy(outputs = reorder(n.id, n.outputs, workspaces = true))
                else -> n
            }
        })
    }

    private fun mergeForCollapse(edges: List<Edge>, collapse: Boolean): List<List<Edge>> =
        if (!collapse) edges.map { listOf(it) }
        else edges.groupBy { Triple(if (it.kind == EdgeKind.RUN_AFTER) 0 else if (it.kind == EdgeKind.WORKSPACE) 2 else 1, it.from.node, it.to.node) }
            .values.toList()

    private fun inputsOf(n: Node): List<Port> = when (n) {
        is TaskNode -> n.inputs
        is PipelineResultsNode -> n.inputs
        is ElementNode -> n.inputs
        else -> emptyList()
    }

    private fun passThrough(n: Node) = n is ElementNode && n.passThrough

    private fun linesOf(n: Node, opts: ViewOptions) = if (n is ElementNode && !opts.collapse) n.lines.size else 0

    private fun outputsOf(n: Node): List<Port> = when (n) {
        is TaskNode -> n.outputs
        is PipelineParamsNode -> n.outputs
        is PipelineWorkspacesNode -> n.outputs
        is ElementNode -> n.outputs
        else -> emptyList()
    }

    private fun wsOf(n: Node, opts: ViewOptions): List<Port> = if (opts.workspaces && n is TaskNode) n.workspaces else emptyList()

    private fun rows(n: Node, opts: ViewOptions) = maxOf(inputsOf(n).size, outputsOf(n).size)

    /** Row index of a port (data rows first, workspace rows after the workspace label). */
    private fun portRowIndex(n: Node, port: String, out: Boolean, ws: Boolean, opts: ViewOptions): Int {
        if (ws && !out) {
            val i = wsOf(n, opts).indexOfFirst { it.name == port }
            return if (i < 0) -1 else rows(n, opts) + i // label space approximated in anchor()
        }
        val list = if (out) outputsOf(n) else inputsOf(n)
        return list.indexOfFirst { it.name == port }
    }

    private fun valueText(p: Port, opts: ViewOptions, m: Metrics): String? {
        if (!opts.literals) return null
        val v = (p.literal ?: return null).ifEmpty { "\"\"" }
        val t = if (v.length > m.literalMax) v.take(m.literalMax - 1) + "…" else v
        // "=" for a value written in the task, "←" for one filled in from the pipeline params
        return (if (p.derived) "← " else "= ") + t
    }

    /**
     * Pipeline params show the value they start with: the default, or what the PipelineRun passes.
     * Trigger bindings show what they take from the event (`$(body.x)`).
     */
    private fun outValueText(n: Node, p: Port, opts: ViewOptions, m: Metrics): String? = when {
        !opts.literals -> null
        n is PipelineParamsNode -> valueText(p, opts, m) ?: "= (no default)"
        n is ElementNode && !n.passThrough -> valueText(p, opts, m)
        else -> null
    }

    private fun size(n: Node, opts: ViewOptions, measure: TextMeasure, m: Metrics): Pair<Int, Int> {
        val sub = subtitle(n)
        var w = maxOf(m.minNodeWidth, measure.width(boxTitle(n), true) + 56, measure.width(sub, false) + 40)
        if (opts.collapse) return w to m.header
        if (n is ElementNode) n.lines.forEach { w = maxOf(w, measure.width(it, false) + 2 * m.portPad) }
        val ins = inputsOf(n)
        val outs = outputsOf(n)
        for (i in 0 until maxOf(ins.size, outs.size)) {
            val inW = ins.getOrNull(i)?.let { p ->
                measure.width(p.name, false) + (valueText(p, opts, m)?.let { measure.width(" $it", false) } ?: 0)
            } ?: 0
            val outW = outs.getOrNull(i)?.takeIf { !passThrough(n) }?.let { p ->
                measure.width(p.name, false) + (outValueText(n, p, opts, m)?.let { measure.width(" $it", false) } ?: 0)
            } ?: 0
            w = maxOf(w, inW + outW + 2 * m.portPad + 24)
        }
        val ws = wsOf(n, opts)
        ws.forEach { w = maxOf(w, measure.width(it.name + " ← " + (it.literal ?: "?"), false) + 2 * m.portPad) }
        val body = linesOf(n, opts) + rows(n, opts)
        if (body == 0 && ws.isEmpty()) return w to m.header
        val h = m.header + body * m.row + (if (ws.isNotEmpty()) m.wsLabel + ws.size * m.row else 0) + m.bottomPad
        return w to h
    }

    /**
     * The title drawn in a box: references left in a task's displayName (run-time values such as results
     * or context) are shortened to `$(…)`, since they can be long; the info panel shows them in full.
     */
    fun boxTitle(n: Node): String =
        if (n is TaskNode && n.displayName != null) ParamReplacements.shorten(n.displayName) else n.title

    fun subtitle(n: Node): String = when (n) {
        is TaskNode -> (if (n.displayName != null) n.task.name + " " else "") + when {
            n.isCustom -> n.task.target.display()
            else -> "→ " + n.task.target.display()
        }
        is ElementNode -> n.kind
        else -> ""
    }

    private fun box(n: Node, column: Int, x: Int, y: Int, w: Int, h: Int, opts: ViewOptions, measure: TextMeasure, m: Metrics): NodeBox {
        if (opts.collapse) return NodeBox(n, column, x, y, w, m.header, emptyList(), null)
        val ports = ArrayList<PortBox>()
        // An element's text lines come first, its port rows after them.
        val first = y + m.header + linesOf(n, opts) * m.row
        inputsOf(n).forEachIndexed { i, p ->
            val top = first + i * m.row
            ports += PortBox(p, PortSide.IN, false, x, top + m.row / 2, top, p.name, valueText(p, opts, m))
        }
        outputsOf(n).forEachIndexed { i, p ->
            val top = first + i * m.row
            // A pass-through row shows its name once, on the input side.
            val label = if (passThrough(n)) "" else p.name
            ports += PortBox(p, PortSide.OUT, n is PipelineWorkspacesNode, x + w, top + m.row / 2, top, label, outValueText(n, p, opts, m))
        }
        val ws = wsOf(n, opts)
        var wsLabelY: Int? = null
        if (ws.isNotEmpty()) {
            val base = first + rows(n, opts) * m.row
            wsLabelY = base
            ws.forEachIndexed { i, p ->
                val top = base + m.wsLabel + i * m.row
                ports += PortBox(p, PortSide.IN, true, x, top + m.row / 2, top, p.name, p.literal?.let { "← $it" })
            }
        }
        return NodeBox(n, column, x, y, w, h, ports, wsLabelY)
    }

    private fun anchor(b: NodeBox, port: String?, side: PortSide, ws: Boolean, opts: ViewOptions): Point? {
        if (port == null || opts.collapse) return null
        val p = b.ports.firstOrNull { it.side == side && it.port.name == port && it.workspace == ws }
            ?: b.ports.firstOrNull { it.side == side && it.port.name == port }
            ?: return null
        return Point(p.anchorX, p.anchorY)
    }
}
