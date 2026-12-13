package com.laamella.tekton.ide.graph

import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBFont
import com.laamella.tekton.analysis.*
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.model.SourceRef
import java.awt.*
import java.awt.Point
import java.awt.event.*
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.PathIterator
import java.awt.geom.Point2D
import java.awt.geom.RoundRectangle2D
import javax.swing.*
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.ceil

/** What is selected in the graph: a node, or one port (whose value is traced). */
sealed interface Selection {
    val node: String

    data class OfNode(override val node: String) : Selection
    data class OfPort(override val node: String, val port: String, val side: PortSide, val workspace: Boolean) : Selection
}

/**
 * Custom-painted pipeline graph (design §8.1). Paints a [GraphLayout] in layout coordinates scaled
 * by HiDPI scale × zoom.
 */
/** Radius of a port dot, in layout units. */
private const val PORT_R = 5

class GraphComponent(private val project: Project) : JComponent(), Scrollable {
    var graph: PipelineGraph? = null
        private set

    /** False until the first [setGraph]: the editor builds its graph in the background, after indexing. */
    private var loaded = false

    /** What the editor was opened for but could not find, e.g. "Pipeline build in build.yaml". */
    private var missing: String? = null

    /** What an empty component says: still loading, or there is nothing to show. */
    val emptyText: String
        get() = when {
            loaded -> missing?.let { "$it not found." } ?: "Open a file with a Tekton Pipeline, PipelineRun or EventListener."
            DumbService.isDumb(project) -> "Loading… (waiting for indexing)"
            else -> "Loading…"
        }
    var layout: GraphLayout? = null
        private set
    // Volatile: the toolbar reads these in update() on a background thread.
    @Volatile var options = ViewOptions()
        private set
    var zoom = 1.0
        private set
    var selection: Selection? = null
        private set

    /** Automatic layout, before the user's moves. */
    private var baseLayout: GraphLayout? = null

    /** Node moves made by dragging, by node id, in layout units. */
    @Volatile var offsets: Map<String, com.laamella.tekton.analysis.Point> = emptyMap()
        private set

    /** Set by [fit]: empty space left of and above the moved nodes is removed, until the next drag. */
    private var cropped = false

    /** The least canvas size during a drag: a canvas that shrinks under the mouse would scroll the view. */
    private var dragSize: Dimension? = null

    /** Called after the user dropped a dragged node, with all offsets of this graph. */
    var onOffsetsChanged: (Map<String, com.laamella.tekton.analysis.Point>) -> Unit = {}

    /** Called when the selection changes, with HTML for the info panel. */
    var onSelectionChanged: (String) -> Unit = {}

    // Painting applies HiDPI scale × zoom to the Graphics, so fonts are taken back to unscaled size.
    private fun unscaled(f: JBFont): JBFont = f.deriveFont(f.size2D / JBUIScale.scale(1f))
    private val baseFont: JBFont get() = unscaled(JBFont.label())
    private val boldFont: JBFont get() = baseFont.asBold()
    private val smallFont: JBFont get() = unscaled(JBFont.small())

    private var hiEdges: Set<Edge> = emptySet()
    private var hiPorts: Set<Triple<String, String, PortSide>> = emptySet()
    private var hiNodes: Set<String> = emptySet()

    init {
        isFocusable = true
        isOpaque = true
        ToolTipManager.sharedInstance().registerComponent(this)
        val mouse = Mouse()
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
        addKeyListener(Keys())
    }

    fun setGraph(g: PipelineGraph?, keepSelection: Boolean, offsets: Map<String, com.laamella.tekton.analysis.Point> = emptyMap(),
                 missing: String? = null) {
        graph = g
        loaded = true
        this.missing = missing
        this.offsets = offsets
        if (!keepSelection || selection?.let { s -> g?.node(s.node) } == null) selection = null
        relayout()
    }

    /** Replaces the node moves, e.g. with none for "Reset Layout". */
    fun setOffsets(o: Map<String, com.laamella.tekton.analysis.Point>) {
        offsets = o
        applyOffsets()
    }

    private fun applyOffsets() {
        val old = layout
        layout = baseLayout?.moved(offsets, cropped, dragging = dragSize != null)
        if (old?.width != layout?.width || old?.height != layout?.height) revalidate()
        repaint()
    }

    fun setOptions(o: ViewOptions) {
        options = o
        relayout()
    }

    fun setZoom(z: Double) {
        zoom = z.coerceIn(0.25, 2.0)
        revalidate()
        repaint()
    }

    fun fit() {
        cropped = true
        applyOffsets()
        val l = layout ?: return
        val vp = (parent as? JViewport)?.extentSize ?: size
        val s = JBUIScale.scale(1f).toDouble()
        setZoom(minOf(1.0, vp.width / (l.width * s), vp.height / (l.height * s)).coerceAtLeast(0.25))
    }

    private fun relayout() {
        val g = graph
        baseLayout = if (g == null) null else GraphLayouter.layout(g, options, measure())
        layout = baseLayout?.moved(offsets, cropped)
        updateHighlights()
        revalidate()
        repaint()
    }

    private fun measure(): TextMeasure {
        val plain = getFontMetrics(baseFont)
        val bold = getFontMetrics(boldFont)
        return TextMeasure { text, isBold -> (if (isBold) bold else plain).stringWidth(text) }
    }

    private val scale: Double get() = JBUIScale.scale(1f) * zoom

    override fun getPreferredSize(): Dimension {
        val l = layout ?: return Dimension(100, 100)
        // Rounded up, except for floating-point noise: a fitted graph must not be a pixel wider than the viewport.
        fun px(units: Int) = ceil(units * scale - 1e-6).toInt()
        val least = dragSize
        return Dimension(max(px(l.width), least?.width ?: 0), max(px(l.height), least?.height ?: 0))
    }

    // ---- Scrollable: fill the viewport when smaller than it.
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = JBUIScale.scale(16)
    override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = if (o == SwingConstants.VERTICAL) r.height else r.width
    override fun getScrollableTracksViewportWidth() = (parent as? JViewport)?.let { it.width > preferredSize.width } ?: false
    override fun getScrollableTracksViewportHeight() = (parent as? JViewport)?.let { it.height > preferredSize.height } ?: false

    private fun toLayout(p: Point) = Point((p.x / scale).toInt(), (p.y / scale).toInt())

    // ---------------------------------------------------------------- selection / trace

    fun select(s: Selection?) {
        selection = s
        updateHighlights()
        repaint()
        onSelectionChanged(InfoText.of(graph, s))
        s?.let { scrollToNode(it.node) }
    }

    private fun scrollToNode(id: String) {
        val n = layout?.nodes?.firstOrNull { it.node.id == id } ?: return
        scrollRectToVisible(Rectangle((n.x * scale).toInt(), (n.y * scale).toInt(), (n.w * scale).toInt(), (n.h * scale).toInt()))
    }

    private fun visibleEdges(): List<Edge> = layout?.edges?.flatMap { it.edges } ?: emptyList()

    private fun updateHighlights() {
        val s = selection
        val edges = visibleEdges()
        val he = HashSet<Edge>()
        val hp = HashSet<Triple<String, String, PortSide>>()
        val hn = HashSet<String>()
        if (s != null) {
            hn += s.node
            fun mark(e: Edge) {
                e.from.port?.let { hp += Triple(e.from.node, it, PortSide.OUT) }
                e.to.port?.let { hp += Triple(e.to.node, it, PortSide.IN) }
            }
            val flow = edges.filter { it.kind != EdgeKind.RUN_AFTER && it.kind != EdgeKind.WORKSPACE }
            fun up(n: String, seen: MutableSet<String>) {
                if (!seen.add(n)) return
                hn += n
                flow.filter { it.to.node == n }.forEach { e ->
                    he += e; mark(e); up(e.from.node, seen)
                }
            }
            fun down(n: String, seen: MutableSet<String>) {
                if (!seen.add(n)) return
                hn += n
                flow.filter { it.from.node == n }.forEach { e ->
                    he += e; mark(e); down(e.to.node, seen)
                }
            }
            when (s) {
                is Selection.OfNode -> {
                    edges.filter { it.from.node == s.node || it.to.node == s.node }.forEach { e ->
                        he += e; hn += e.from.node; hn += e.to.node
                        e.from.port?.let { hp += Triple(e.from.node, it, PortSide.OUT) }
                        e.to.port?.let { hp += Triple(e.to.node, it, PortSide.IN) }
                    }
                    up(s.node, HashSet()); down(s.node, HashSet())
                }
                is Selection.OfPort -> {
                    hp += Triple(s.node, s.port, s.side)
                    if (s.side == PortSide.IN) {
                        val wsKind = s.workspace
                        edges.filter { it.to.node == s.node && it.to.port == s.port && (it.kind == EdgeKind.WORKSPACE) == wsKind }.forEach { e ->
                            he += e; e.from.port?.let { hp += Triple(e.from.node, it, PortSide.OUT) }; up(e.from.node, HashSet())
                        }
                        if (!wsKind) down(s.node, HashSet())
                    } else {
                        edges.filter { it.from.node == s.node && it.from.port == s.port }.forEach { e ->
                            he += e; e.to.port?.let { hp += Triple(e.to.node, it, PortSide.IN) }; hn += e.to.node
                            if (e.kind != EdgeKind.WORKSPACE) down(e.to.node, HashSet())
                        }
                        up(s.node, HashSet())
                    }
                }
            }
        }
        hiEdges = he; hiPorts = hp; hiNodes = hn
    }

    // ---------------------------------------------------------------- painting

    override fun paintComponent(g0: Graphics) {
        val g = g0.create() as Graphics2D
        try {
            g.color = Colors.background
            g.fillRect(0, 0, width, height)
            val l = layout
            if (l == null) {
                g.color = Colors.secondary
                g.font = JBFont.label()
                GraphicsUtil.applyRenderingHints(g)
                g.drawString(emptyText, JBUIScale.scale(16), JBUIScale.scale(28))
                return
            }
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.scale(scale, scale)
            paintFinallyBand(g, l)
            l.edges.forEach { paintEdge(g, it) }
            l.nodes.forEach { paintNode(g, l, it) }
        } finally {
            g.dispose()
        }
    }

    private fun paintFinallyBand(g: Graphics2D, l: GraphLayout) {
        val b = l.finallyBand ?: return
        val shape = RoundRectangle2D.Double(b.x.toDouble(), b.y.toDouble(), b.w.toDouble(), b.h.toDouble(), 12.0, 12.0)
        g.color = Colors.finallyFill
        g.fill(shape)
        g.color = Colors.border
        g.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(4f, 4f), 0f)
        g.draw(shape)
        g.font = smallFont
        g.color = Colors.secondary
        g.drawString("FINALLY", b.x + 10, b.y + 14)
    }

    private fun paintEdge(g: Graphics2D, r: EdgeRoute) {
        val sel = selection != null
        val hi = r.edges.any { it in hiEdges }
        val (color, stroke) = when (r.kind) {
            EdgeKind.DATA, EdgeKind.PIPELINE_PARAM, EdgeKind.PIPELINE_RESULT -> Colors.dataEdge to BasicStroke(1.6f)
            EdgeKind.WORKSPACE -> Colors.workspace to BasicStroke(1.3f)
            // Node to node (task order, `when` guards, which element uses which): the backbone of every view, as
            // thick as the node borders and in their color.
            EdgeKind.RUN_AFTER, EdgeKind.WHEN, EdgeKind.TRIGGER -> Colors.border to BasicStroke(Colors.STRUCTURE)
        }
        // A selection dims the edges off its flow; the rest keep their color and width.
        g.color = if (sel && !hi) Colors.dim(color) else color
        g.stroke = stroke
        // An edge into a port stops at the dot's rim, so the arrow head stays outside the dot instead of under it.
        val pts = if (r.toPort) r.points.dropLast(1) + r.points.last().let { it.copy(x = it.x - PORT_R - 1) } else r.points
        val path = if (r.around) roundedPath(pts) else curvedPath(pts)
        g.draw(path)
        // Arrow head at the end, larger for thick edges.
        val end = pts.last()
        val size = if (stroke.lineWidth > 2f) 1.5 else 1.0
        g.stroke = BasicStroke(1f)
        val head = Path2D.Double()
        head.moveTo(end.x.toDouble(), end.y.toDouble())
        head.lineTo(end.x - 7.0 * size, end.y - 4.0 * size)
        head.lineTo(end.x - 7.0 * size, end.y + 4.0 * size)
        head.closePath()
        g.fill(head)
        if (r.edges.size > 1) {
            val mid = pts[pts.size / 2]
            val a = pts[(pts.size - 1) / 2]
            g.font = smallFont
            g.drawString("×${r.edges.size}", (a.x + mid.x) / 2 + 4, (a.y + mid.y) / 2 - 4)
        }
    }

    private fun curvedPath(pts: List<com.laamella.tekton.analysis.Point>): Path2D {
        val path = Path2D.Double()
        path.moveTo(pts[0].x.toDouble(), pts[0].y.toDouble())
        for ((a, b) in pts.zipWithNext()) {
            val dx = max(30.0, (b.x - a.x) * 0.5)
            path.curveTo(a.x + dx, a.y.toDouble(), b.x - dx, b.y.toDouble(), b.x.toDouble(), b.y.toDouble())
        }
        return path
    }

    /** Straight lines through [pts] with rounded corners. */
    private fun roundedPath(pts: List<com.laamella.tekton.analysis.Point>): Path2D {
        val path = Path2D.Double()
        path.moveTo(pts[0].x.toDouble(), pts[0].y.toDouble())
        for (i in 1 until pts.size - 1) {
            val p = pts[i]
            val before = p.distance(pts[i - 1])
            val after = p.distance(pts[i + 1])
            if (before == 0.0 || after == 0.0) continue
            val radius = minOf(8.0, before / 2, after / 2)
            fun towards(o: com.laamella.tekton.analysis.Point, d: Double) = Point2D.Double(p.x + (o.x - p.x) * radius / d, p.y + (o.y - p.y) * radius / d)
            val a = towards(pts[i - 1], before)
            val b = towards(pts[i + 1], after)
            path.lineTo(a.x, a.y)
            path.quadTo(p.x.toDouble(), p.y.toDouble(), b.x, b.y)
        }
        path.lineTo(pts.last().x.toDouble(), pts.last().y.toDouble())
        return path
    }

    private fun com.laamella.tekton.analysis.Point.distance(o: com.laamella.tekton.analysis.Point) =
        Point2D.distance(x.toDouble(), y.toDouble(), o.x.toDouble(), o.y.toDouble())

    private fun paintNode(g: Graphics2D, l: GraphLayout, b: NodeBox) {
        val m = l.metrics
        val n = b.node
        val sel = selection
        val dimmed = sel != null && n.id !in hiNodes
        val composite = g.composite
        if (dimmed) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.35f)

        val severity = n.severity
        val hasError = severity == Severity.ERROR
        val hasWarning = severity == Severity.WARNING
        val hasWeak = severity == Severity.WEAK
        val synthetic = n.synthetic
        val selected = sel is Selection.OfNode && sel.node == n.id

        val shape = RoundRectangle2D.Double(b.x.toDouble(), b.y.toDouble(), b.w.toDouble(), b.h.toDouble(), 10.0, 10.0)
        g.color = if (synthetic) Colors.syntheticFill else Colors.nodeFill
        g.fill(shape)
        // Header divider before the border, so the border covers its ends.
        if ((n.lines.isNotEmpty() || b.ports.isNotEmpty()) && !options.collapse) {
            g.color = Colors.separator
            g.drawLine(b.x, b.y + m.header - 2, b.x + b.w, b.y + m.header - 2)
        }
        g.color = when {
            hasError -> Colors.error
            hasWarning -> Colors.warning
            // Selection keeps the border's colour family and only darkens and thickens it, like a problem border.
            selected -> Colors.foreground
            else -> Colors.border
        }
        val width = if (selected) Colors.STRUCTURE + 1f else Colors.STRUCTURE
        g.stroke = if (n.dashed) BasicStroke(width, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(7f, 4f), 0f)
        else BasicStroke(width)
        g.draw(shape)

        // Header.
        g.color = when (n.marker) {
            Marker.WORKSPACE -> Colors.workspace
            Marker.PIPELINE -> Colors.runAfter
            Marker.FINALLY -> Colors.finallyMarker
            Marker.DATA -> Colors.data
        }
        g.fillRoundRect(b.x + 12, b.y + 12, 8, 8, 3, 3)
        g.font = boldFont
        g.color = Colors.foreground
        val badge = when {
            hasError -> "✖"
            hasWarning -> "▲"
            hasWeak -> "●"
            n.pending -> "…"
            n.unresolved -> "?"
            else -> null
        }
        val titleRight = b.x + b.w - (if (badge != null) 26 else 10)
        drawClipped(g, GraphLayouter.boxTitle(n), b.x + 26, b.y + 19, titleRight)
        val sub = GraphLayouter.subtitle(n)
        if (sub.isNotEmpty()) {
            g.font = smallFont
            g.color = Colors.secondary
            drawClipped(g, sub, b.x + 26, b.y + 33, b.x + b.w - 10)
        }
        if (badge != null) {
            g.font = boldFont
            g.color = when {
                hasError -> Colors.error
                hasWarning -> Colors.warning
                else -> Colors.secondary
            }
            g.drawString(badge, b.x + b.w - 20, b.y + 19)
        }
        if (n.lines.isNotEmpty() && !options.collapse) {
            g.font = smallFont
            g.color = Colors.foreground
            n.lines.forEachIndexed { i, line -> drawClipped(g, line, b.x + m.portPad, b.y + m.header + i * m.row + 15, b.x + b.w - 8) }
        }

        // Workspace label.
        b.wsLabelY?.let { wy ->
            g.font = smallFont
            g.color = Colors.secondary
            g.drawString("workspaces", b.x + 12, wy + 13)
        }

        g.composite = composite
        b.ports.forEach { paintPort(g, m, b, it) }
    }

    private fun paintPort(g: Graphics2D, m: Metrics, b: NodeBox, p: PortBox) {
        val sel = selection
        val key = Triple(b.node.id, p.port.name, p.side)
        val dimmed = sel != null && key !in hiPorts && !(sel is Selection.OfNode && sel.node == b.node.id)
        val composite = g.composite
        if (dimmed) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.3f)
        val selected = sel is Selection.OfPort && sel.node == b.node.id && sel.port == p.port.name && sel.side == p.side
        if (selected) {
            g.color = Colors.selectedRow
            // A param and a result share a row: light up only the selected port's half.
            val half = b.w / 2
            when {
                p.workspace -> g.fillRect(b.x + 2, p.rowTop, b.w - 4, m.row)
                p.side == PortSide.IN -> g.fillRect(b.x + 2, p.rowTop, half - 2, m.row)
                else -> g.fillRect(b.x + half, p.rowTop, b.w - half - 2, m.row)
            }
        }
        // Dot.
        val cx = p.anchorX.toDouble()
        val cy = p.anchorY.toDouble()
        val r = PORT_R.toDouble()
        val dot = java.awt.geom.Ellipse2D.Double(cx - r, cy - r, 2 * r, 2 * r)
        when {
            p.workspace -> { g.color = Colors.workspace; g.fill(java.awt.geom.Rectangle2D.Double(cx - 4.5, cy - 4.5, 9.0, 9.0)) }
            else -> when (p.port.state) {
                PortState.BOUND, PortState.MATRIX -> { g.color = Colors.data; g.fill(dot) }
                PortState.DEFAULTED -> { g.color = Colors.nodeFill; g.fill(dot); g.color = Colors.runAfter; g.stroke = BasicStroke(1.5f); g.draw(dot) }
                PortState.MISSING_REQUIRED, PortState.NO_VALUE -> {
                    g.color = Colors.nodeFill; g.fill(dot); g.color = if (p.port.state == PortState.NO_VALUE) Colors.warning else Colors.error
                    g.stroke = BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(2.5f, 2f), 0f); g.draw(dot)
                }
                PortState.UNKNOWN -> { g.color = Colors.error; g.fill(dot) }
                PortState.UNUSED -> { g.color = Colors.nodeFill; g.fill(dot); g.color = Colors.secondary; g.stroke = BasicStroke(2f); g.draw(dot) }
            }
        }
        // Label.
        g.font = if (p.port.inferred) baseFont.asItalic() else baseFont
        val bad = p.port.state == PortState.MISSING_REQUIRED || p.port.state == PortState.UNKNOWN
        g.color = when {
            bad -> Colors.error
            p.port.state == PortState.NO_VALUE -> Colors.warning
            // A defaulted param reads like a bound one; its hollow port and "= default" value show the difference.
            p.port.state == PortState.UNUSED -> Colors.secondary
            else -> Colors.foreground
        }
        val baseline = p.rowTop + 15
        val label = if (p.port.state == PortState.MATRIX) p.label + " [ ]" else p.label
        val fm = g.fontMetrics
        if (p.side == PortSide.IN) {
            val x = b.x + m.portPad
            g.drawString(label, x, baseline)
            if (p.port.state == PortState.UNKNOWN) g.drawLine(x, baseline - 4, x + fm.stringWidth(label), baseline - 4)
            p.value?.let { v ->
                g.color = Colors.secondary
                val vx = x + fm.stringWidth(label) + fm.stringWidth(" ")
                drawClipped(g, v, vx, baseline, b.x + b.w - m.portPad)
            }
        } else {
            val right = b.x + b.w - m.portPad
            val v = p.value
            if (v == null) {
                g.drawString(label, right - fm.stringWidth(label), baseline)
            } else {
                val x = right - fm.stringWidth("$label $v")
                g.drawString(label, x, baseline)
                g.color = Colors.secondary
                g.drawString(v, x + fm.stringWidth("$label "), baseline)
            }
        }
        g.composite = composite
    }

    private fun drawClipped(g: Graphics2D, text: String, x: Int, y: Int, right: Int) {
        val fm = g.fontMetrics
        var t = text
        if (fm.stringWidth(t) > right - x) {
            while (t.isNotEmpty() && fm.stringWidth("$t…") > right - x) t = t.dropLast(1)
            t = "$t…"
        }
        g.drawString(t, x, y)
    }

    // ---------------------------------------------------------------- tooltips

    override fun getToolTipText(e: MouseEvent): String? {
        val l = layout ?: return null
        val p = toLayout(e.point)
        l.portAt(p.x, p.y)?.let { (n, pb) -> return InfoText.portTooltip(graph, n.node, pb) }
        l.nodeAt(p.x, p.y)?.let { return InfoText.nodeTooltip(graph, it.node) }
        edgeAt(l, p)?.let { r -> return InfoText.edgeTooltip(graph, r) }
        return null
    }

    private fun edgeAt(l: GraphLayout, p: Point): EdgeRoute? {
        // Hit test on the drawn line, flattened to straight pieces.
        return l.edges.firstOrNull { r ->
            val line = (if (r.around) roundedPath(r.points) else curvedPath(r.points)).getPathIterator(null, 1.0)
            val c = DoubleArray(6)
            var x = 0.0
            var y = 0.0
            var hit = false
            while (!line.isDone && !hit) {
                if (line.currentSegment(c) == PathIterator.SEG_LINETO) hit = Line2D.ptSegDist(x, y, c[0], c[1], p.x.toDouble(), p.y.toDouble()) < 5
                x = c[0]
                y = c[1]
                line.next()
            }
            hit
        }
    }

    // ---------------------------------------------------------------- navigation

    fun navigateToSelection() {
        val s = selection ?: return
        val n = graph?.node(s.node) ?: return
        val src: SourceRef? = when (s) {
            is Selection.OfNode -> n.source
            is Selection.OfPort -> portOf(n, s)?.source
        }
        TektonModel.navigate(project, src)
    }

    private fun portOf(n: Node, s: Selection.OfPort): Port? = n.port(s.port, s.side, s.workspace)

    /** Go to the YAML, to the definition it refers to, and open a referenced Pipeline in its own graph tab. */
    private fun showPopup(e: MouseEvent, n: Node) {
        val menu = JPopupMenu()
        menu.add(JMenuItem("Go to ${n.kindLabel}").apply {
            isEnabled = n.source != null
            addActionListener { TektonModel.navigate(project, n.source) }
        })
        n.definition?.let { def ->
            menu.add(JMenuItem("Go to ${n.resolved?.kind ?: "Task"} Definition").apply { addActionListener { TektonModel.navigate(project, def) } })
        }
        val p = n.resolved as? com.laamella.tekton.model.Pipeline
        if (p != null) {
            menu.addSeparator()
            menu.add(JMenuItem("Open Pipeline").apply {
                addActionListener { TektonGraphService.getInstance(project).open(GraphTarget(p.kind, p.name, p.source.file)) }
            })
        }
        menu.show(this, e.x, e.y)
    }

    /**
     * Dragging a node moves it (stored as an offset on top of the automatic layout); dragging empty
     * space pans the view.
     */
    private inner class Mouse : MouseAdapter() {
        private var dragStart: Point? = null
        private var viewStart: Point? = null
        private var dragged = false
        private var dragNode: NodeBox? = null
        private var nodeStart = com.laamella.tekton.analysis.Point(0, 0)
        private var pressPoint = Point()

        override fun mousePressed(e: MouseEvent) {
            requestFocusInWindow()
            dragStart = e.locationOnScreen
            viewStart = (parent as? JViewport)?.viewPosition
            dragged = false
            dragNode = null
            pressPoint = e.point
            if (e.isPopupTrigger) { popup(e); return }
            if (SwingUtilities.isLeftMouseButton(e)) {
                val p = toLayout(e.point)
                dragNode = baseLayout?.let { layout?.nodeAt(p.x, p.y) }
                nodeStart = dragNode?.let { shiftedOffset(it.node.id) } ?: com.laamella.tekton.analysis.Point(0, 0)
            }
        }

        override fun mouseReleased(e: MouseEvent) {
            if (e.isPopupTrigger) popup(e)
            if (dragNode != null && dragged) onOffsetsChanged(offsets)
            if (dragSize != null) { dragSize = null; applyOffsets(); revalidate() }
            if (dragNode != null) cursor = Cursor.getDefaultCursor()
            dragStart = null
            dragNode = null
        }

        private fun popup(e: MouseEvent) {
            val l = layout ?: return
            val p = toLayout(e.point)
            l.nodeAt(p.x, p.y)?.let { n -> select(Selection.OfNode(n.node.id)); showPopup(e, n.node) }
        }

        override fun mouseDragged(e: MouseEvent) {
            val s = dragStart ?: return
            val node = dragNode
            if (node != null) {
                if (abs(e.x - pressPoint.x) + abs(e.y - pressPoint.y) > 3) dragged = true
                if (!dragged) return
                dragSize = preferredSize // never less than the last dragSize, so this only grows
                cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                // Component coordinates, so the node stays under the cursor while the view scrolls.
                moveNode(node, nodeStart, ((e.x - pressPoint.x) / scale).toInt(), ((e.y - pressPoint.y) / scale).toInt())
                scrollRectToVisible(Rectangle(e.x - JBUIScale.scale(20), e.y - JBUIScale.scale(20), JBUIScale.scale(40), JBUIScale.scale(40)))
                return
            }
            // Screen coordinates for panning: the component itself moves under the cursor.
            val dx = e.locationOnScreen.x - s.x
            val dy = e.locationOnScreen.y - s.y
            if (abs(dx) + abs(dy) > 3) dragged = true
            val vp = parent as? JViewport ?: return
            val v = viewStart ?: return
            val maxX = max(0, width - vp.width)
            val maxY = max(0, height - vp.height)
            vp.viewPosition = Point((v.x - dx).coerceIn(0, maxX), (v.y - dy).coerceIn(0, maxY))
        }

        override fun mouseClicked(e: MouseEvent) {
            if (dragged || e.button != MouseEvent.BUTTON1) return
            val l = layout ?: return
            val p = toLayout(e.point)
            // Double-click navigates to the YAML; its first click has already selected.
            val nav = e.clickCount == 2
            val hitPort = l.portAt(p.x, p.y)
            if (hitPort != null) {
                val (n, pb) = hitPort
                val s = Selection.OfPort(n.node.id, pb.port.name, pb.side, pb.workspace)
                if (nav) { select(s); navigateToSelection(); return }
                select(if (selection == s) null else s)
                return
            }
            val node = l.nodeAt(p.x, p.y)
            if (node != null) {
                val s = Selection.OfNode(node.node.id)
                if (nav) { select(s); navigateToSelection(); return }
                select(if (selection == s) null else s)
                return
            }
            select(null)
        }

        override fun mouseWheelMoved(e: MouseWheelEvent) {
            if (e.isControlDown || e.isMetaDown) {
                setZoom(zoom * if (e.wheelRotation < 0) 1.1 else 1 / 1.1)
                onZoomChanged()
            } else {
                parent?.parent?.dispatchEvent(SwingUtilities.convertMouseEvent(this@GraphComponent, e, parent.parent))
            }
        }
    }

    /** The node's offset from the automatic layout as it is shown, so with the [GraphLayout.shift]. */
    private fun shiftedOffset(id: String): com.laamella.tekton.analysis.Point {
        val o = offsets[id] ?: com.laamella.tekton.analysis.Point(0, 0)
        val s = layout?.shift ?: return o
        return com.laamella.tekton.analysis.Point(o.x + s.x, o.y + s.y)
    }

    /** Moves [node] (as it was when the drag started, with offset [start]) by a layout-unit delta. */
    private fun moveNode(node: NodeBox, start: com.laamella.tekton.analysis.Point, dx: Int, dy: Int) {
        val base = baseLayout?.nodes?.firstOrNull { it.node.id == node.node.id } ?: return
        // A shift that keeps the graph on the canvas becomes part of the offsets, or the other nodes would
        // move when this drag changes it.
        if (layout?.shift != com.laamella.tekton.analysis.Point(0, 0))
            offsets = offsets + baseLayout?.nodes.orEmpty().associate { it.node.id to shiftedOffset(it.node.id) }
        cropped = false
        val ox = (start.x + dx).coerceAtLeast(GraphLayout.MIN_X - base.x)
        val oy = (start.y + dy).coerceAtLeast(GraphLayout.MIN_Y - base.y)
        offsets = offsets + (node.node.id to com.laamella.tekton.analysis.Point(ox, oy))
        applyOffsets()
    }

    var onZoomChanged: () -> Unit = {}

    private inner class Keys : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
            val l = layout ?: return
            // Leave shortcuts with modifiers (Ctrl+F4 closes the tab) to the IDE.
            if (e.modifiersEx and (KeyEvent.CTRL_DOWN_MASK or KeyEvent.ALT_DOWN_MASK or KeyEvent.META_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK) != 0) return
            when (e.keyCode) {
                KeyEvent.VK_ENTER, KeyEvent.VK_F4 -> { navigateToSelection(); e.consume() }
                KeyEvent.VK_ESCAPE -> { select(null); e.consume() }
                KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT, KeyEvent.VK_UP, KeyEvent.VK_DOWN -> {
                    val cur = l.nodes.firstOrNull { it.node.id == selection?.node }
                    val next = if (cur == null) l.nodes.firstOrNull() else nearest(l, cur, e.keyCode)
                    next?.let { select(Selection.OfNode(it.node.id)) }
                    e.consume()
                }
            }
        }
    }

    private fun nearest(l: GraphLayout, from: NodeBox, key: Int): NodeBox? {
        val fx = from.x + from.w / 2
        val fy = from.y + from.h / 2
        return l.nodes.filter { it !== from }.filter {
            val cx = it.x + it.w / 2
            val cy = it.y + it.h / 2
            when (key) {
                KeyEvent.VK_LEFT -> cx < fx - 1
                KeyEvent.VK_RIGHT -> cx > fx + 1
                KeyEvent.VK_UP -> cy < fy - 1 && it.column == from.column
                else -> cy > fy + 1 && it.column == from.column
            }
        }.minByOrNull {
            val dx = (it.x + it.w / 2 - fx).toDouble()
            val dy = (it.y + it.h / 2 - fy).toDouble()
            dx * dx + 4 * dy * dy
        }
    }
}

/**
 * Graph colors. Text, border and separator follow platform theme keys; the diagram-specific colors
 * use `TektonGraph.*` keys so a theme can override them, with light/dark fallbacks.
 */
object Colors {
    /** Line width of the graph's structure: node borders and node-to-node edges (layout units). */
    const val STRUCTURE = 2.5f

    private fun key(name: String, light: Int, dark: Int) = JBColor.namedColor("TektonGraph.$name", JBColor(light, dark))
    private fun key(name: String, light: Color, dark: Color) = JBColor.namedColor("TektonGraph.$name", JBColor(light, dark))

    val background = key("background", 0xFFFFFF, 0x1E1F22)
    val nodeFill = key("nodeFill", 0xF7F8FA, 0x2B2D30)
    val syntheticFill = key("syntheticFill", 0xF0F1F4, 0x26282B)
    val border = JBColor.namedColor("Component.borderColor", JBColor(0xC9CCD6, 0x4E5157))
    val separator = JBColor.namedColor("Separator.separatorColor", JBColor(0xE4E6EB, 0x393B40))
    val foreground = JBColor.namedColor("Label.foreground", JBColor(0x1E1F22, 0xDFE1E5))
    val secondary = JBColor.namedColor("Label.infoForeground", JBColor(0x6C707E, 0x9DA0A8))
    val data = key("data", 0x3574F0, 0x548AF7)
    /**
     * Param and result edges: a soft blue that sits next to the grey node edges (`Component.borderColor`)
     * instead of over them. No platform key means this; the values are New UI palette Blue9 (light)
     * and Blue3 (dark), the same lightness steps as that grey.
     */
    val dataEdge = key("dataEdge", 0xA0BDF8, 0x35538F)
    val runAfter = key("runAfter", 0x8C8F99, 0x868A91)
    val workspace = key("workspace", 0x208A70, 0x4FB3A0)
    val error = key("error", 0xE55765, 0xF75464)
    val warning = key("warning", 0xC29A27, 0xD6AE44)
    val finallyMarker = key("finallyMarker", 0x8A5CD6, 0xB189F5)
    val finallyFill = key("finallyFill", Color(0x8A, 0x5C, 0xD6, 12), Color(0xB1, 0x89, 0xF5, 12))
    val selectedRow = key("selectedRow", Color(0x35, 0x74, 0xF0, 30), Color(0x54, 0x8A, 0xF7, 40))

    /** Translucent version of a theme color, for de-emphasised edges. */
    fun dim(c: Color): Color = ColorUtil.withAlpha(c, 40 / 255.0)
}
