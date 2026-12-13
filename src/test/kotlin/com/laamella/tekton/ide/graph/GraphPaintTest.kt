package com.laamella.tekton.ide.graph

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.ViewOptions
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.Pipeline
import org.jetbrains.yaml.psi.YAMLFile
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Paints the graph off-screen: catches paint-time exceptions and leaves a PNG to look at. */
class GraphPaintTest : BasePlatformTestCase() {
    override fun getTestDataPath() = "src/test/testData"

    /** Reported: an editor restored at startup said "Open a file with a Tekton Pipeline" while its graph was loading. */
    fun testEmptyTextSaysLoadingUntilFirstGraph() {
        val c = GraphComponent(project)
        assertEquals("Loading…", c.emptyText)
        c.setGraph(null, keepSelection = false)
        assertEquals("Open a file with a Tekton Pipeline, PipelineRun or EventListener.", c.emptyText)
    }

    fun testPaintAllOptionCombinations() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val g = TektonModel.graph(project, p, f)
        val c = GraphComponent(project)
        c.setGraph(g, keepSelection = false)
        val variants = mapOf(
            "default" to ViewOptions(),
            "all" to ViewOptions(true, true, true, true, false),
            "collapsed" to ViewOptions(collapse = true),
        )
        for ((name, opts) in variants) {
            c.setOptions(opts)
            c.select(if (name == "all") Selection.OfPort("build", "commit", com.laamella.tekton.analysis.PortSide.IN, false) else null)
            val size = c.preferredSize
            c.setSize(size)
            val img = BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_ARGB)
            val gr = img.createGraphics()
            c.paint(gr)
            gr.dispose()
            assertTrue(size.width > 200 && size.height > 100)
            File("build/graph-$name.png").also { it.parentFile.mkdirs() }.let { ImageIO.write(img, "png", it) }
        }
    }

    /** Seen in the IDE: after "Fit" a horizontal scrollbar stayed, for a graph one pixel wider than the viewport. */
    fun testFittedGraphNeedsNoScrollbar() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        c.setGraph(TektonModel.graph(project, p, f), keepSelection = false)
        val full = c.preferredSize
        val viewport = javax.swing.JViewport().apply { view = c }
        for (less in 1..200) {
            viewport.setSize(full.width - less, full.height * 2)
            c.fit()
            assertTrue("width ${c.preferredSize.width} in ${viewport.width}", c.preferredSize.width <= viewport.width)
            viewport.setSize(full.width * 2, full.height - less)
            c.fit()
            assertTrue("height ${c.preferredSize.height} in ${viewport.height}", c.preferredSize.height <= viewport.height)
        }
    }

    fun testDraggingANodeMovesItAndReportsOffsets() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        c.setGraph(TektonModel.graph(project, p, f), keepSelection = false)
        c.setZoom(1.0)
        c.size = c.preferredSize
        var reported: Map<String, com.laamella.tekton.analysis.Point>? = null
        c.onOffsetsChanged = { reported = it }
        val build = c.layout!!.nodes.first { it.node.id == "build" }
        val s = com.intellij.ui.scale.JBUIScale.scale(1f)
        val x = ((build.x + build.w / 2) * s).toInt()
        val y = ((build.y + 10) * s).toInt()
        fun send(id: Int, px: Int, py: Int) = c.dispatchEvent(
            MouseEvent(c, id, 0, if (id == MouseEvent.MOUSE_RELEASED) 0 else MouseEvent.BUTTON1_DOWN_MASK, px, py, 1, false, MouseEvent.BUTTON1))
        send(MouseEvent.MOUSE_PRESSED, x, y)
        send(MouseEvent.MOUSE_DRAGGED, x + (40 * s).toInt(), y + (60 * s).toInt())
        send(MouseEvent.MOUSE_RELEASED, x + (40 * s).toInt(), y + (60 * s).toInt())
        val moved = c.layout!!.nodes.first { it.node.id == "build" }
        assertTrue(kotlin.math.abs(build.x + 40 - moved.x) <= 1)
        assertTrue(kotlin.math.abs(build.y + 60 - moved.y) <= 1)
        assertEquals(c.offsets, reported)
        // A drag is not a click: the selection is untouched. Resetting restores the automatic layout.
        assertNull(c.selection)
        c.setOffsets(emptyMap())
        assertEquals(build, c.layout!!.nodes.first { it.node.id == "build" })
    }

    /** Issue #13: a drag in a graph that was shifted to fit moves only the dragged node, without a jump. */
    fun testDraggingInAShiftedGraphMovesOnlyThatNode() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        val far = com.laamella.tekton.analysis.Point(-3000, -2000)
        c.setGraph(TektonModel.graph(project, p, f), keepSelection = false, offsets = mapOf("build" to far))
        c.setZoom(1.0)
        c.size = c.preferredSize
        val before = c.layout!!.nodes.associate { it.node.id to (it.x to it.y) }
        val build = c.layout!!.nodes.first { it.node.id == "build" }
        val s = com.intellij.ui.scale.JBUIScale.scale(1f)
        val x = ((build.x + build.w / 2) * s).toInt()
        val y = ((build.y + 10) * s).toInt()
        assertTrue("the node is on the canvas", x > 0 && y > 0)
        for ((id, dx, dy) in listOf(Triple(MouseEvent.MOUSE_PRESSED, 0, 0), Triple(MouseEvent.MOUSE_DRAGGED, 40, 60), Triple(MouseEvent.MOUSE_RELEASED, 40, 60)))
            c.dispatchEvent(MouseEvent(c, id, 0, if (id == MouseEvent.MOUSE_RELEASED) 0 else MouseEvent.BUTTON1_DOWN_MASK,
                x + (dx * s).toInt(), y + (dy * s).toInt(), 1, false, MouseEvent.BUTTON1))
        val after = c.layout!!.nodes.associate { it.node.id to (it.x to it.y) }
        assertEquals(before - "build", after - "build")
        assertTrue(kotlin.math.abs(build.x + 40 - after.getValue("build").first) <= 1)
        assertTrue(kotlin.math.abs(build.y + 60 - after.getValue("build").second) <= 1)
    }

    /** Issue #13: Fit left the space of a column that was empty after moving its nodes. */
    fun testFitLeavesNoEmptySpaceAroundMovedNodes() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        val g = TektonModel.graph(project, p, f)
        c.setGraph(g, keepSelection = false)
        // All nodes in one column, far from the top left corner.
        val offsets = c.layout!!.nodes.withIndex().associate { (i, n) ->
            n.node.id to com.laamella.tekton.analysis.Point(900 - n.x, 700 + i * 300 - n.y)
        }
        c.setGraph(g, keepSelection = false, offsets = offsets)
        javax.swing.JViewport().apply { view = c; setSize(800, 600) }
        c.fit()
        val l = c.layout!!
        val margin = l.metrics.margin
        // Lines between nodes in one column run around them.
        val corners = l.edges.flatMap { it.points }.map { it.x }
        assertEquals(margin, (l.nodes.map { it.x } + corners).min())
        assertEquals(margin, l.nodes.minOf { it.y })
        assertEquals((l.nodes.map { it.x + it.w } + corners).max() + margin, l.width)
        assertEquals(l.nodes.maxOf { it.y + it.h } + margin, l.height)
        assertEquals("fitting does not change the saved moves", offsets, c.offsets)
    }

    /** Issue #13: a canvas that shrinks under the mouse would scroll the view and drag the node along. */
    fun testCanvasDoesNotShrinkDuringADrag() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        c.setGraph(TektonModel.graph(project, p, f), keepSelection = false,
            offsets = mapOf("build" to com.laamella.tekton.analysis.Point(3000, 0)))
        c.setZoom(1.0)
        c.size = c.preferredSize
        val before = c.preferredSize
        val build = c.layout!!.nodes.first { it.node.id == "build" }
        val s = com.intellij.ui.scale.JBUIScale.scale(1f)
        val x = ((build.x + build.w / 2) * s).toInt()
        val y = ((build.y + 10) * s).toInt()
        fun send(id: Int, dx: Int) = c.dispatchEvent(MouseEvent(c, id, 0,
            if (id == MouseEvent.MOUSE_RELEASED) 0 else MouseEvent.BUTTON1_DOWN_MASK, x + (dx * s).toInt(), y, 1, false, MouseEvent.BUTTON1))
        send(MouseEvent.MOUSE_PRESSED, 0)
        send(MouseEvent.MOUSE_DRAGGED, -1000)
        assertEquals(before.width, c.preferredSize.width)
        // Nor after it grew in the same drag.
        send(MouseEvent.MOUSE_DRAGGED, 500)
        val grown = c.preferredSize.width
        assertTrue(grown > before.width)
        send(MouseEvent.MOUSE_DRAGGED, -1000)
        assertEquals(grown, c.preferredSize.width)
        send(MouseEvent.MOUSE_RELEASED, -1000)
        assertTrue(c.preferredSize.width < before.width)
    }

    fun testDoubleClickNavigatesToThePipelineTask() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        c.setGraph(TektonModel.graph(project, p, f), keepSelection = false)
        c.setZoom(1.0)
        c.size = c.preferredSize
        val build = c.layout!!.nodes.first { it.node.id == "build" }
        val s = com.intellij.ui.scale.JBUIScale.scale(1f)
        val x = ((build.x + build.w / 2) * s).toInt()
        val y = ((build.y + 10) * s).toInt()
        fun click(count: Int, modifiers: Int = 0) = c.dispatchEvent(
            MouseEvent(c, MouseEvent.MOUSE_CLICKED, 0, modifiers, x, y, count, false, MouseEvent.BUTTON1))
        val caret = myFixture.editor.caretModel
        caret.moveToOffset(0)
        // Single clicks only select, also with Ctrl held.
        click(1, MouseEvent.CTRL_DOWN_MASK)
        assertEquals(Selection.OfNode("build"), c.selection)
        assertEquals(0, caret.offset)
        click(1)
        click(2)
        assertEquals(Selection.OfNode("build"), c.selection)
        assertEquals(c.graph!!.node("build")!!.source!!.startOffset, caret.offset)
    }

    /** A param and a result share a row; selecting one highlights only its half (bug: the whole row lit up). */
    fun testSelectedPortHighlightsOnlyItsSide() {
        val f = myFixture.configureByText("row.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: x
                  params:
                    - name: a
                      value: "1"
                  taskSpec:
                    params:
                      - name: a
                    results:
                      - name: sum
                    steps:
                      - image: bash
        """.trimIndent()) as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().first()
        val c = GraphComponent(project)
        c.setGraph(TektonModel.graph(project, p, f), keepSelection = false)
        c.setOptions(ViewOptions(pipelineParams = false, literals = false))
        c.setZoom(1.0)
        c.size = c.preferredSize
        val box = c.layout!!.nodes.first { it.node.id == "x" }
        val row = box.ports.first { it.port.name == "a" }.rowTop
        val s = com.intellij.ui.scale.JBUIScale.scale(1f)
        fun pixels(sel: Selection?): Pair<Int, Int> {
            c.select(sel)
            val img = BufferedImage(c.width, c.height, BufferedImage.TYPE_INT_ARGB)
            val gr = img.createGraphics()
            c.paint(gr)
            gr.dispose()
            val y = ((row + 2) * s).toInt()
            return img.getRGB(((box.x + box.w * 0.45) * s).toInt(), y) to img.getRGB(((box.x + box.w * 0.55) * s).toInt(), y)
        }
        val (inLeft, inRight) = pixels(Selection.OfPort("x", "a", com.laamella.tekton.analysis.PortSide.IN, false))
        val (outLeft, outRight) = pixels(Selection.OfPort("x", "sum", com.laamella.tekton.analysis.PortSide.OUT, false))
        assertTrue("input selection must not light up the result's half", inLeft != inRight)
        assertTrue("result selection must not light up the input's half", outLeft != outRight)
        assertEquals(inLeft, outRight)
    }
}
