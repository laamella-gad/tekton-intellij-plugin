package com.laamella.tekton.ide.graph

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.ElementNode
import com.laamella.tekton.analysis.PipelineGraph
import com.laamella.tekton.analysis.Severity
import com.laamella.tekton.analysis.ViewOptions
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.EventListener
import org.jetbrains.yaml.psi.YAMLFile
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** The EventListener view (design §8.4). */
class TriggerGraphTest : BasePlatformTestCase() {

    private fun graph(): PipelineGraph {
        myFixture.addFileToProject("pipelines.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: build-and-deploy
            spec:
              params:
                - name: revision
              tasks: []
        """.trimIndent())
        myFixture.addFileToProject("triggers.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerBinding
            metadata:
              name: push-binding
            spec:
              params:
                - name: revision
                  value: $(body.after)
            ---
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: build-template
            spec:
              params:
                - name: revision
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: PipelineRun
                  metadata:
                    generateName: build-run-
                  spec:
                    pipelineRef:
                      name: build-and-deploy
                    params:
                      - name: revision
                        value: $(tt.params.revision)
            ---
            apiVersion: triggers.tekton.dev/v1beta1
            kind: Trigger
            metadata:
              name: labelled
              labels:
                team: a
            spec:
              bindings:
                - ref: push-binding
              template:
                ref: build-template
        """.trimIndent())
        val f = myFixture.configureByText("listener.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: github-push
            spec:
              triggers:
                - name: build
                  interceptors:
                    - ref: {name: github}
                    - ref: {name: cel}
                  bindings:
                    - ref: push-binding
                  template:
                    ref: build-template
                - name: scan
                  bindings:
                    - name: revision
                      value: $(body.after)
                  template:
                    ref: scan-template
              triggerGroups:
                - name: team-a
                  triggerSelector:
                    labelSelector:
                      matchLabels:
                        team: a
        """.trimIndent()) as YAMLFile
        val el = PsiLoader.load(f).map { it.resource }.filterIsInstance<EventListener>().single()
        return TektonModel.triggerGraph(project, el, f)
    }

    private fun PipelineGraph.el(title: String) = nodes.filterIsInstance<ElementNode>().single { it.title == title }
    private fun PipelineGraph.next(title: String) = edges.filter { it.from.node == el(title).id }.map { node(it.to.node)!!.title }

    fun testColumnsAndSharedRefs() {
        val g = graph()
        val columns = g.nodes.filterIsInstance<ElementNode>().groupBy { it.column }.toSortedMap()
            .values.map { col -> col.map { it.title } }
        assertEquals(listOf(
            listOf("github-push"),
            listOf("team-a"),
            listOf("build", "scan", "labelled"),
            listOf("push-binding", "(inline bindings)"),
            listOf("build-template", "scan-template"),
            listOf("build-run-"),
            listOf("build-and-deploy"),
        ), columns)
        // push-binding is shared by the inline trigger and the selected Trigger resource: one node.
        assertEquals(listOf("build", "scan", "team-a"), g.next("github-push"))
        assertEquals(listOf("labelled"), g.next("team-a"))
        assertEquals(2, g.edges.count { it.to.node == g.el("push-binding").id })
        assertEquals(listOf("interceptor github", "interceptor cel"), g.el("build").lines)
        assertEquals(listOf("revision = $(body.after)"), g.el("(inline bindings)").lines)
        assertEquals(listOf("params revision"), g.el("build-template").lines)
        assertEquals("Pipeline", g.el("build-and-deploy").resolved?.kind)
    }

    fun testUnresolvedRefsAndBadges() {
        val g = graph()
        val scan = g.el("scan-template")
        assertTrue(scan.unresolved)
        assertEquals(Severity.ERROR, scan.severity)
        assertEquals(listOf("TriggerTemplate 'scan-template' not found in the project"), scan.issues.map { it.message })
        assertFalse(g.el("build-template").unresolved)
        assertTrue(g.el("build-template").issues.isEmpty())
    }

    fun testPaintsAndLeavesModifiedKeysToTheIde() {
        val c = GraphComponent(project)
        c.setGraph(graph(), keepSelection = false)
        for ((name, opts) in mapOf("triggers" to ViewOptions(), "triggers-collapsed" to ViewOptions(collapse = true))) {
            c.setOptions(opts)
            val size = c.preferredSize
            c.setSize(size)
            val img = BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_ARGB)
            val gr = img.createGraphics()
            c.paint(gr)
            gr.dispose()
            File("build/graph-$name.png").also { it.parentFile.mkdirs() }.let { ImageIO.write(img, "png", it) }
        }
        // Ctrl+F4 closes the tab: the graph must not consume it as "navigate".
        val ctrlF4 = KeyEvent(c, KeyEvent.KEY_PRESSED, 0, KeyEvent.CTRL_DOWN_MASK, KeyEvent.VK_F4, KeyEvent.CHAR_UNDEFINED)
        c.keyListeners.forEach { it.keyPressed(ctrlF4) }
        assertFalse(ctrlF4.isConsumed)
        val down = KeyEvent(c, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_DOWN, KeyEvent.CHAR_UNDEFINED)
        c.keyListeners.forEach { it.keyPressed(down) }
        assertTrue(down.isConsumed)
    }
}
