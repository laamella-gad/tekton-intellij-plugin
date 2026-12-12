package com.laamella.tekton.ide.usages

import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.TektonResource
import org.jetbrains.yaml.psi.YAMLFile

/** "Used by" for Tasks and StepActions (design §8.5). */
class TektonUsagesTest : BasePlatformTestCase() {

    private fun resource(path: String, kind: String): TektonResource {
        val f = psiManager.findFile(myFixture.findFileInTempDir(path)) as YAMLFile
        return PsiLoader.load(f).map { it.resource }.single { it.kind == kind }
    }

    fun testUsersAreFoundWhereTheRefResolvesToTheResource() {
        myFixture.addFileToProject("tasks.yaml", """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: build
            spec:
              steps:
                - name: s
                  image: alpine
            ---
            apiVersion: tekton.dev/v1beta1
            kind: StepAction
            metadata:
              name: greet
            spec:
              image: alpine
        """.trimIndent())
        myFixture.addFileToProject("pipeline.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: a
                  taskRef:
                    name: build
                - name: b
                  taskSpec:
                    steps:
                      - name: hello
                        ref:
                          name: greet
                - name: inner
                  pipelineSpec:
                    tasks:
                      - name: e
                        taskRef:
                          name: build
                - name: other
                  taskRef:
                    name: missing
              finally:
                - name: c
                  taskRef:
                    name: build
        """.trimIndent())
        myFixture.addFileToProject("runs.yaml", """
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: pr
            spec:
              pipelineSpec:
                tasks:
                  - name: x
                    taskRef:
                      name: build
            ---
            apiVersion: tekton.dev/v1
            kind: TaskRun
            metadata:
              name: tr
            spec:
              taskRef:
                name: build
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: uses-greet
            spec:
              steps:
                - ref:
                    name: greet
        """.trimIndent())
        myFixture.addFileToProject("template.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: tt
            spec:
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: TaskRun
                  metadata:
                    name: run
                  spec:
                    taskRef:
                      name: build
        """.trimIndent())
        val build = TektonUsages.of(project, resource("tasks.yaml", "Task"))
        assertEquals(setOf(
            "Pipeline p › a", "Pipeline p › inner › e", "Pipeline p › c",
            "PipelineRun pr › x", "TaskRun tr", "TriggerTemplate tt › TaskRun run",
        ), build.map { it.label }.toSet())
        // Pipeline tasks of a top-level Pipeline or PipelineRun can be selected in its graph.
        val a = build.single { it.label == "Pipeline p › a" }
        assertEquals("p" to "a", a.graph?.name to a.node)
        assertNull(build.single { it.label == "Pipeline p › inner › e" }.graph)

        val greet = TektonUsages.of(project, resource("tasks.yaml", "StepAction"))
        assertEquals(setOf("Pipeline p › b › step hello", "Task uses-greet › step 1"), greet.map { it.label }.toSet())

        val provider = UsagesLineMarkerProvider()
        fun marked(text: String) = myFixture.configureByText("k${text.hashCode()}.yaml", text).let { f ->
            PsiTreeUtil.collectElements(f) { true }.any { provider.getLineMarkerInfo(it) != null }
        }
        for (kind in listOf("Task", "ClusterTask", "StepAction")) assertTrue(kind, marked("apiVersion: tekton.dev/v1\nkind: $kind\nmetadata:\n  name: x\n"))
        assertFalse(marked("apiVersion: tekton.dev/v1\nkind: Pipeline\nmetadata:\n  name: x\n"))
    }
}
