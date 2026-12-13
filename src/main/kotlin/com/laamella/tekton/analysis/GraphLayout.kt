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
    /** Header text lines wider than this many characters do not widen the node; the painter cuts them with "…". */
    val lineMax: Int = 48,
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

    fun movedBy(o: Point) = copy(x = x + o.x, y = y + o.y, wsLabelY = wsLabelY?.let { it + o.y },
        ports = ports.map { it.copy(anchorX = it.anchorX + o.x, anchorY = it.anchorY + o.y, rowTop = it.rowTop + o.y) })
}

data class Point(val x: Int, val y: Int)

/**
 * A drawn edge; [edges] holds more than one edge when collapsed nodes merge parallel edges. [toPort] says the
 * route ends on a port dot rather than on a node's header. [around] says the points are the corners of a line
 * that runs around its two nodes, because its end lies left of its start; otherwise a curve runs through them.
 */
data class EdgeRoute(val edges: List<Edge>, val points: List<Point>, val toPort: Boolean = false, val around: Boolean = false) {
    val kind get() = edges.first().kind
}

data class Rect(val x: Int, val y: Int, val w: Int, val h: Int)

/**
 * Positions of everything drawn. [shift] is how far [moved] shifted the whole graph to keep it on the canvas.
 */
data class GraphLayout(val nodes: List<NodeBox>, val edges: List<EdgeRoute>, val width: Int, val height: Int,
                       val finallyBand: Rect?, val metrics: Metrics, val shift: Point = Point(0, 0)) {
    fun nodeAt(x: Int, y: Int) = nodes.lastOrNull { it.contains(x, y) }

    /**
     * This layout with nodes moved by the user ([offsets] by node id, in layout units). Offsets of
     * nodes that are not in the layout are ignored. A moved node is painted on top; edges keep their
     * waypoints only while both ends moved by the same amount, otherwise they run directly between
     * the ports, or around the two nodes when they have to run back to the left ([Detours]). The finally band follows moved finally tasks and spans the height of the graph.
     *
     * The canvas ends a margin after the rightmost and lowest thing drawn, also when that is smaller than the
     * automatic layout. Empty space on the left and top stays, unless [crop] is set: removing it moves every
     * node, which must not happen while the user drags one.
     *
     * The automatic layout may have changed since the user moved a node, so an offset can end above or
     * left of the canvas. The whole graph then shifts right and down ([shift]), which keeps its arrangement.
     * It also shifts to show lines that run around a node at the left side, but not while [dragging].
     */
    fun moved(offsets: Map<String, Point>, crop: Boolean = false, dragging: Boolean = false): GraphLayout {
        val off = offsets.filter { (id, o) -> (o.x != 0 || o.y != 0) && nodes.any { it.node.id == id } }
        if (off.isEmpty()) return this
        fun of(id: String) = off[id] ?: Point(0, 0)
        val boxes = nodes.map { b ->
            b.movedBy(of(b.node.id))
        }.sortedBy { it.node.id in off }
        val direct = edges.map { r ->
            val a = of(r.edges.first().from.node)
            val b = of(r.edges.first().to.node)
            if (a == Point(0, 0) && b == Point(0, 0)) return@map r
            val start = r.points.first().let { Point(it.x + a.x, it.y + a.y) }
            val end = r.points.last().let { Point(it.x + b.x, it.y + b.y) }
            val mids = if (a == b) r.points.subList(1, r.points.size - 1).map { Point(it.x + a.x, it.y + a.y) } else emptyList()
            r.copy(points = listOf(start) + mids + end)
        }
        val routes = Detours.route(direct, boxes)
        // Waypoints count with the height of the dummy they stand for, as in the automatic layout.
        val mids = routes.flatMap { it.points.drop(1).dropLast(1) }
        val half = metrics.dummyHeight / 2
        val minX = (boxes.map { it.x } + if (dragging) emptyList() else mids.map { it.x }).min()
        val minY = (boxes.map { it.y } + if (dragging) emptyList() else mids.map { it.y - half }).min()
        val w = (boxes.map { it.x + it.w } + mids.map { it.x }).max() + metrics.margin
        val h = (boxes.map { it.y + it.h } + mids.map { it.y + half }).max() + metrics.margin
        val band = finallyBand?.let { band ->
            val fin = boxes.filter { it.node.marker == Marker.FINALLY }
            if (fin.isEmpty()) return@let band
            val x1 = fin.minOf { it.x } - 14
            // Starts 18 above the highest node, as in the automatic layout, and no lower than it did there.
            val y1 = if (crop) minY - 18 else minOf(band.y, minY - 18)
            Rect(x1, y1, fin.maxOf { it.x + it.w } + 14 - x1, h - 6 - y1)
        }
        val shift = if (crop) Point(metrics.margin - minX, metrics.margin - minY)
            else Point(maxOf(0, MIN_X - minX), maxOf(0, MIN_Y - minY))
        return GraphLayout(
            boxes.map { it.movedBy(shift) },
            routes.map { r -> r.copy(points = r.points.map { Point(it.x + shift.x, it.y + shift.y) }) },
            w + shift.x, h + shift.y,
            band?.let { it.copy(x = it.x + shift.x, y = it.y + shift.y) }, metrics, shift,
        )
    }

    fun portAt(x: Int, y: Int): Pair<NodeBox, PortBox>? {
        val n = nodeAt(x, y) ?: return null
        val p = n.ports.firstOrNull { y >= it.rowTop && y < it.rowTop + metrics.row &&
            (if (it.side == PortSide.IN) x < n.x + n.w / 2 else x >= n.x + n.w / 2 || it.workspace) }
        return p?.let { n to it }
    }

    companion object {
        /** The least position of a moved node: inside the canvas, with room above for the finally band label. */
        const val MIN_X = 14
        const val MIN_Y = 24
    }
}

/**
 * Lines whose end lies left of their start, which only happens after the user moved nodes. A curve would run
 * behind both nodes, so such a line leaves to the right, crosses through the space between the two nodes (or
 * below both, when they are beside each other) and enters its target from the left. Lines that share a node or
 * that space each get their own lane, ordered so that lines which need not cross don't. Other nodes in the way
 * are not avoided.
 */
private object Detours {
    private const val LANE = 8
    /** From a node to its nearest lane: room for the rounded corner, and on the left for the arrow head too. */
    private const val OUT = 14
    private const val IN = 24

    private class Detour(val route: EdgeRoute, val from: NodeBox, val to: NodeBox) {
        val start = route.points.first()
        val end = route.points.last()
        val up = to.y + to.h + LANE <= from.y
        val between = up || from.y + from.h + LANE <= to.y
        var right = 0
        var left = 0
        var lane = 0
    }

    private class Lane(val x1: Int, val x2: Int, val y: Int)

    fun route(routes: List<EdgeRoute>, boxes: List<NodeBox>): List<EdgeRoute> {
        val byId = boxes.associateBy { it.node.id }
        val detours = routes.filter { it.points.size == 2 && it.points[1].x < it.points[0].x }.mapNotNull { r ->
            val e = r.edges.first()
            Detour(r, byId[e.from.node] ?: return@mapNotNull null, byId[e.to.node] ?: return@mapNotNull null)
        }
        if (detours.isEmpty()) return routes

        // Beside the nodes, the line that starts or ends furthest from the crossing space is the outermost.
        for (ds in detours.groupBy { it.from }.values) {
            val (up, down) = ds.partition { it.up }
            (down.sortedByDescending { it.start.y } + up.sortedBy { it.start.y })
                .forEachIndexed { i, d -> d.right = d.from.x + d.from.w + OUT + i * LANE }
        }
        for (ds in detours.groupBy { it.to }.values) {
            val (fromAbove, fromBelow) = ds.partition { it.between && !it.up }
            (fromAbove.sortedBy { it.end.y } + fromBelow.sortedByDescending { it.end.y })
                .forEachIndexed { i, d -> d.left = d.to.x - IN - i * LANE }
        }

        val used = ArrayList<Lane>()
        for (ds in detours.groupBy { it.from to it.to }.values) {
            val lanes = ds.sortedByDescending { it.start.y }
            val a = lanes.first().from
            val b = lanes.first().to
            val x1 = lanes.minOf { it.left }
            val x2 = lanes.maxOf { it.right }
            val depth = (lanes.size - 1) * LANE
            val first: List<Int>
            if (lanes.first().between) {
                val top = minOf(a.y + a.h, b.y + b.h)
                val bottom = maxOf(a.y, b.y)
                val mid = (top + bottom - depth) / 2
                // The middle of the space, else as near to it as other lines allow.
                first = (listOf(mid) + (1..(bottom - top) / LANE).flatMap { listOf(mid + it * LANE, mid - it * LANE) })
                    .filter { it == mid || (it > top && it + depth < bottom) }
            } else {
                val below = maxOf(a.y + a.h, b.y + b.h) + OUT
                first = (0..used.size + detours.size).map { below + it * LANE }
            }
            fun free(y: Int) = lanes.indices.none { i ->
                used.any { it.x1 < x2 && x1 < it.x2 && kotlin.math.abs(it.y - (y + i * LANE)) < LANE }
            }
            val y = first.firstOrNull(::free) ?: first.first()
            lanes.forEachIndexed { i, d ->
                d.lane = y + i * LANE
                used += Lane(d.left, d.right, d.lane)
            }
        }
        val routed = detours.associate { d ->
            d.route to d.route.copy(around = true, points = listOf(d.start, Point(d.right, d.start.y), Point(d.right, d.lane),
                Point(d.left, d.lane), Point(d.left, d.end.y), d.end))
        }
        return routes.map { routed[it] ?: it }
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
        val visible = graph.nodes.filter { it.visible(opts) }
        val ids = visible.map { it.id }.toSet()
        val edges = graph.edges.filter { e ->
            e.from.node in ids && e.to.node in ids && (e.kind != EdgeKind.WORKSPACE || opts.workspaces)
        }

        // 2. Columns.
        val stages = graph.stages()
        val shift = if (visible.any { it.placement == Placement.FIRST }) 1 else 0
        val column = HashMap<String, Int>()
        stages.forEachIndexed { i, s -> s.forEach { column[it.id] = i + shift } }
        val lastTaskCol = stages.size - 1 + shift
        for (n in visible) when (n.placement) {
            Placement.FIRST -> column[n.id] = 0
            Placement.LAST -> column[n.id] = lastTaskCol + 1
            Placement.FIXED -> column[n.id] = n.column
            Placement.STAGE -> {}
        }
        val columnCount = (column.values.maxOrNull() ?: 0) + 1

        // 3. Node sizes (independent of position).
        val sizes = visible.associate { it.id to size(it, opts, measure, m) }

        // 4. Items per column, with virtual waypoints for long edges.
        val columns = List(columnCount) { ArrayList<Item>() }
        val itemOf = HashMap<String, NodeItem>()
        visible.forEachIndexed { i, n ->
            val it = NodeItem(n, column[n.id]!!, if (n.order < 0) i else n.order)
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
            val toPort = anchor(b, e.to.port, PortSide.IN, ws, opts)
            val end = toPort ?: Point(b.x, b.y + m.header / 2)
            val mids = (waypoints[r] ?: emptyList()).map { d -> Point(colX[d.column] + colWidth[d.column] / 2, y[d]!! + m.dummyHeight / 2) }
            EdgeRoute(r, listOf(start) + mids + end, toPort != null)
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
        val inIndex = graph.nodes.associate { n -> n.id to n.inputs.withIndex().associate { it.value.name to it.index } }
        val wsIndex = graph.nodes.associate { n -> n.id to n.workspaces.withIndex().associate { it.value.name to it.index } }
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
        // A pass-through node's outputs are its inputs: they keep the input order.
        return graph.copy(nodes = graph.nodes.map { n ->
            if (n.passThrough || n.outputs.isEmpty()) n else n.withOutputs(reorder(n.id, n.outputs, n.outputsAreWorkspaces))
        })
    }

    private fun mergeForCollapse(edges: List<Edge>, collapse: Boolean): List<List<Edge>> =
        if (!collapse) edges.map { listOf(it) }
        else edges.groupBy { Triple(if (it.kind == EdgeKind.RUN_AFTER) 0 else if (it.kind == EdgeKind.WORKSPACE) 2 else 1, it.from.node, it.to.node) }
            .values.toList()

    private fun linesOf(n: Node, opts: ViewOptions) = if (opts.collapse) 0 else n.lines.size

    private fun wsOf(n: Node, opts: ViewOptions): List<Port> = if (opts.workspaces) n.workspaces else emptyList()

    private fun rows(n: Node, opts: ViewOptions) = maxOf(n.inputs.size, n.outputs.size)

    /** Row index of a port (data rows first, workspace rows after the workspace label). */
    private fun portRowIndex(n: Node, port: String, out: Boolean, ws: Boolean, opts: ViewOptions): Int {
        if (ws && !out) {
            val i = wsOf(n, opts).indexOfFirst { it.name == port }
            return if (i < 0) -1 else rows(n, opts) + i // label space approximated in anchor()
        }
        val list = if (out) n.outputs else n.inputs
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
     * The value beside an input port, or beside an output port of a node where values start (pipeline
     * params: the default or what the PipelineRun passes; bindings: what they take from the event).
     * A port with no value at all, not even a reference, shows that it has no default.
     */
    private fun shownValue(p: Port, opts: ViewOptions, m: Metrics): String? = when {
        !opts.literals -> null
        else -> valueText(p, opts, m) ?: if (p.expression == null && p.state != PortState.UNKNOWN) "= (no default)" else null
    }

    private fun outValueText(n: Node, p: Port, opts: ViewOptions, m: Metrics): String? =
        if (n.outputValues) shownValue(p, opts, m) else null

    private fun size(n: Node, opts: ViewOptions, measure: TextMeasure, m: Metrics): Pair<Int, Int> {
        val sub = subtitle(n)
        var w = maxOf(m.minNodeWidth, measure.width(boxTitle(n), true) + 56, measure.width(sub, false) + 40)
        if (opts.collapse) return w to m.header
        n.lines.forEach { w = maxOf(w, measure.width(if (it.length > m.lineMax) it.take(m.lineMax - 1) + "…" else it, false) + 2 * m.portPad) }
        val ins = n.inputs
        val outs = n.outputs
        for (i in 0 until maxOf(ins.size, outs.size)) {
            val inW = ins.getOrNull(i)?.let { p ->
                measure.width(p.name, false) + (shownValue(p, opts, m)?.let { measure.width(" $it", false) } ?: 0)
            } ?: 0
            val outW = outs.getOrNull(i)?.takeIf { !n.passThrough }?.let { p ->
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
    fun boxTitle(n: Node): String = n.boxTitle

    fun subtitle(n: Node): String = n.subtitle

    private fun box(n: Node, column: Int, x: Int, y: Int, w: Int, h: Int, opts: ViewOptions, measure: TextMeasure, m: Metrics): NodeBox {
        if (opts.collapse) return NodeBox(n, column, x, y, w, m.header, emptyList(), null)
        val ports = ArrayList<PortBox>()
        // An element's text lines come first, its port rows after them.
        val first = y + m.header + linesOf(n, opts) * m.row
        n.inputs.forEachIndexed { i, p ->
            val top = first + i * m.row
            ports += PortBox(p, PortSide.IN, false, x, top + m.row / 2, top, p.name, shownValue(p, opts, m))
        }
        n.outputs.forEachIndexed { i, p ->
            val top = first + i * m.row
            // A pass-through row shows its name once, on the input side.
            val label = if (n.passThrough) "" else p.name
            ports += PortBox(p, PortSide.OUT, n.outputsAreWorkspaces, x + w, top + m.row / 2, top, label, outValueText(n, p, opts, m))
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
