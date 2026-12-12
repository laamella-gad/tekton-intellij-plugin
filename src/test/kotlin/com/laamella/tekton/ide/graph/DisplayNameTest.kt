package com.laamella.tekton.ide.graph

import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.GraphLayouter
import com.laamella.tekton.analysis.PipelineGraph
import com.laamella.tekton.analysis.TaskNode
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.TektonResource
import org.jetbrains.yaml.psi.YAMLFile

/** Pipeline task boxes are titled with the displayName Tekton would show (tektoncd/pipeline apply.go, pipelinerunstate.go). */
class DisplayNameTest : BasePlatformTestCase() {
    private val spec = """
        displayName: Build things
        params:
          - name: registry
            default: docker.io
          - name: image
            default: $(params.registry)/app
          - name: tags
            type: array
            default: [v1, v2]
          - name: cfg
            type: object
            properties:
              env: {}
            default:
              env: dev
        tasks:
          - name: a
            displayName: push $(params.image):$(params.tags[1]) to $(params.cfg.env) via $(params["registry"])
            taskRef: {name: t}
          - name: b
            displayName: for $(params.who) in $(context.pipelineRun.name)
            params:
              - name: who
                value: $(params.registry)
            taskRef: {name: t}
          - name: m
            displayName: $(params.registry) $(params.os) $(params.who)
            params:
              - name: who
                value: $(params.registry)
            matrix:
              params:
                - name: os
                  value: [linux, mac]
              include:
                - name: arm build
                  params:
                    - name: arch
                      value: arm
            taskRef: {name: t}
          - name: c
            taskRef: {name: t}
    """.trimIndent()

    private fun indent(s: String, n: Int) = s.lines().joinToString("\n") { " ".repeat(n) + it }

    private fun load(): Pair<YAMLFile, List<TektonResource>> {
        val f = myFixture.configureByText("p.yaml", """
            |apiVersion: tekton.dev/v1
            |kind: Pipeline
            |metadata:
            |  name: p
            |spec:
            |${indent(spec, 2)}
            |---
            |apiVersion: tekton.dev/v1
            |kind: PipelineRun
            |metadata:
            |  name: run
            |spec:
            |  params:
            |    - name: registry
            |      value: quay.io
            |  pipelineSpec:
            |${indent(spec, 4)}
            |""".trimMargin()) as YAMLFile
        return f to PsiLoader.load(f).map { it.resource }
    }

    private fun graph(kind: String): PipelineGraph {
        val (f, rs) = load()
        val r = rs.first { it.kind == kind }
        return TektonModel.graph(project, TektonModel.pipelineOf(project, r, f)!!, f)
    }

    private fun titles(g: PipelineGraph) = g.taskNodes.associate { it.task.name to it.title }

    fun testTitlesAreSubstitutedDisplayNames() {
        assertEquals(mapOf(
            "a" to "push docker.io/app:v2 to dev via docker.io",
            "b" to "for docker.io in \$(context.pipelineRun.name)",
            // matrixed: pipeline params are not replaced in the displayName, but in the task's params
            "m" to "\$(params.registry) \$(params.os) docker.io",
            "c" to "c",
        ), titles(graph("Pipeline")))
    }

    fun testRunValuesAreUsedAsIs() {
        assertEquals(mapOf(
            "a" to "push quay.io/app:v2 to dev via quay.io",
            "b" to "for quay.io in \$(context.pipelineRun.name)",
            // getDisplayName also replaces the run's string params
            "m" to "quay.io \$(params.os) quay.io",
            "c" to "c",
        ), titles(graph("PipelineRun")))
    }

    fun testUnresolvableDefaultsLeaveItAsWritten() {
        // a cycle fails ApplyParameters (resolveStringParamRecursively), so no run gets a name from it
        val f = myFixture.configureByText("loop.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: loop
            spec:
              params:
                - name: x
                  default: $(params.y)
                - name: y
                  default: $(params.x)
                - name: z
                  default: zed
              tasks:
                - name: a
                  displayName: $(params.z)
                  taskRef: {name: t}
        """.trimIndent()) as YAMLFile
        val p = PsiLoader.load(f).map { it.resource }.single()
        assertEquals("\$(params.z)", titles(TektonModel.graph(project, TektonModel.pipelineOf(project, p, f)!!, f))["a"])
    }

    fun testSubtitleAndInfoNameTheTask() {
        val g = graph("Pipeline")
        val a = g.node("a") as TaskNode
        assertEquals("a → t", GraphLayouter.subtitle(a))
        assertEquals("→ t", GraphLayouter.subtitle(g.node("c")!!))
        // run-time references are shortened in the box, kept in full in the info panel
        assertEquals("for docker.io in \$(…)", GraphLayouter.boxTitle(g.node("b")!!))
        assertEquals("c", GraphLayouter.boxTitle(g.node("c")!!))
        assertTrue(InfoText.of(g, Selection.OfNode("b")).contains("\$(context.pipelineRun.name)"))
        val info = InfoText.of(g, Selection.OfNode("a"))
        assertTrue(info, info.contains("<code>a</code>"))
        assertTrue(info, info.contains("push \$(params.image)"))
        val m = InfoText.of(g, Selection.OfNode("m"))
        assertTrue(m, m.contains("arm build"))
    }

    fun testPipelineDisplayNameInTabTooltip() {
        val (f, _) = load()
        val service = TektonGraphService.getInstance(project)
        val target = GraphTarget("Pipeline", "p", f.virtualFile.url)
        assertEquals("Build things", service.displayNameOf(target))
        assertEquals("Build things", service.displayNameOf(GraphTarget("PipelineRun", "run", f.virtualFile.url)))
        val tabs = EditorTabTitleProvider.EP_NAME.extensionList.filterIsInstance<TektonGraphTabTitleProvider>().single()
        assertEquals("Pipeline p (Build things) in ${f.virtualFile.presentableUrl}",
            tabs.getEditorTabTooltipText(project, TektonGraphFile(target, "p", "Build things")))
    }
}
