package com.laamella.tekton.ide.graph

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.loader.TektonResourceIndex

class TargetsTest : BasePlatformTestCase() {
    private fun pipeline(desc: String) = """
        apiVersion: tekton.dev/v1
        kind: Pipeline
        metadata:
          name: test-sast-unicode-check
        spec:
          description: $desc
          tasks:
            - name: a
              taskSpec:
                steps:
                  - image: alpine
    """.trimIndent()

    fun testSameNamedPipelinesInDifferentFolders() {
        for (v in listOf("0.1", "0.2", "0.3")) myFixture.addFileToProject("archived-tasks/sast-unicode-check/$v/tests/test-sast-unicode-check.yaml", pipeline(v))
        val all = TektonResourceIndex.all(project, setOf("Pipeline", "PipelineRun"))
        assertEquals(3, all.size)
        val labels = GraphTarget.disambiguate(all.map { GraphTarget(it.resource.kind, it.resource.name, it.resource.source.file) }).map { it.toString() }
        assertEquals(listOf("0.1", "0.2", "0.3").map { "test-sast-unicode-check (Pipeline) · $it" }, labels)
    }

    fun testDisambiguationEdgeCases() {
        val a = GraphTarget("Pipeline", "p", "file:///r/x/p.yaml")
        val b = GraphTarget("Pipeline", "p", "file:///r/x/q.yaml")
        val c = GraphTarget("Pipeline", "other", "file:///r/y/p.yaml")
        val d = GraphTarget("Pipeline", "p", "file:///r/x/sub/p.yaml")
        GraphTarget.disambiguate(listOf(a, b, c, d))
        assertEquals(listOf("p.yaml", "q.yaml", "", "sub"), listOf(a, b, c, d).map { it.detail })
        assertEquals("other (Pipeline)", c.toString())
    }
}
