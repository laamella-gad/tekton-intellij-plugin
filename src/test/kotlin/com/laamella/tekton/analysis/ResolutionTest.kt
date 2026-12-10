package com.laamella.tekton.analysis

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile

class ResolutionTest : BasePlatformTestCase() {
    private fun task(version: String, param: String) = """
        apiVersion: tekton.dev/v1
        kind: Task
        metadata:
          name: scan
          labels:
            app.kubernetes.io/version: "$version"
        spec:
          params:
            - name: $param
          steps:
            - name: s
              image: alpine
    """.trimIndent()

    private fun pipeline(version: String) = """
        apiVersion: tekton.dev/v1
        kind: Pipeline
        metadata:
          name: p
        spec:
          tasks:
            - name: scan
              taskRef:
                name: scan
                version: $version
              params:
                - name: new-param
                  value: x
    """.trimIndent()

    private fun graphFor(version: String): PipelineGraph {
        myFixture.addFileToProject("task/scan/0.1/scan.yaml", task("0.1", "old-param"))
        myFixture.addFileToProject("task/scan/0.2/scan.yaml", task("0.2", "new-param"))
        val f = myFixture.addFileToProject("pipelines/p.yaml", pipeline(version)) as YAMLFile
        val p = PsiLoader.load(f).single().resource as Pipeline
        return TektonModel.graph(project, p, f)
    }

    fun testExactVersionWins() {
        val n = graphFor("\"0.2\"").node("scan") as TaskNode
        assertEquals("0.2", n.resolved?.version)
        assertEquals(PortState.BOUND, n.inputs.single().state)
    }

    fun testCurrentMeansHighest() {
        assertEquals("0.2", (graphFor("current").node("scan") as TaskNode).resolved?.version)
    }

    fun testUnknownVersionIsUnresolved() {
        assertTrue((graphFor("\"0.4\"").node("scan") as TaskNode).isUnresolved)
    }

    fun testPipelinesAsCodeInlinesAnnotatedTasks() {
        myFixture.addFileToProject(".tekton/tasks/switch.yaml", """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: switch
            spec:
              steps:
                - name: s
                  image: alpine
                  workingDir: ${'$'}(workspaces.source.path)
        """.trimIndent())
        val f = myFixture.addFileToProject(".tekton/pull-request.yaml", """
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: pr
              annotations:
                pipelinesascode.tekton.dev/task: "[.tekton/tasks/switch.yaml, git-clone]"
            spec:
              pipelineSpec:
                workspaces:
                  - name: source
                tasks:
                  - name: switch
                    taskRef:
                      name: switch
                    workspaces:
                      - name: source
                        workspace: source
        """.trimIndent()) as YAMLFile
        val run = PsiLoader.load(f).single().resource as PipelineRun
        val g = TektonModel.graph(project, TektonModel.pipelineOf(project, run, f)!!, f)
        val n = g.node("switch") as TaskNode
        assertEquals("switch (Pipelines-as-Code)", n.task.target.display())
        // Task declares no workspaces; under PaC the binding is propagated, not unknown.
        assertTrue(n.workspaces.none { it.state == PortState.UNKNOWN })
    }
}
