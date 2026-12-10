package com.laamella.tekton.ide.graph

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.ViewOptions
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.Pipeline
import org.jetbrains.yaml.psi.YAMLFile
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Paints the graph off-screen: catches paint-time exceptions and leaves a PNG to look at. */
class GraphPaintTest : BasePlatformTestCase() {
    override fun getTestDataPath() = "src/test/testData"

    fun testPaintAllOptionCombinations() {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().single()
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
}
