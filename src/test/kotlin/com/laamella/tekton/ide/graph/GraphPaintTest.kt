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
}
