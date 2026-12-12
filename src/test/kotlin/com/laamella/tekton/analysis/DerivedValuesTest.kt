package com.laamella.tekton.analysis

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import org.jetbrains.yaml.psi.YAMLFile

/** Param ports show their value with pipeline params filled in, as Tekton does before the run (apply.go, param_types.go). */
class DerivedValuesTest : BasePlatformTestCase() {
    private val spec = """
        params:
          - name: registry
            default: docker.io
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
          - name: prev
            taskSpec:
              results:
                - name: x
              steps:
                - image: bash
          - name: use
            params:
              - name: img
                value: $(params.registry)/app
              - name: mixed
                value: $(params.registry):$(tasks.prev.results.x)
              - name: list
                value: ["$(params.tags[*])", extra]
              - name: all
                value: $(params.tags[*])
              - name: whole
                value: $(params.cfg[*])
              - name: lit
                value: plain
              - name: ws
                value: $(workspaces.source.path)/Dockerfile
              - name: only-result
                value: $(tasks.prev.results.x)
            taskSpec:
              params:
                - name: img
                - name: mixed
                - name: list
                  type: array
                - name: all
                  type: array
                - name: whole
                  type: object
                  properties:
                    env: {}
                - name: lit
                - name: ws
                - name: only-result
              steps:
                - image: bash
    """.trimIndent()

    private fun indent(s: String, n: Int) = s.lines().joinToString("\n") { " ".repeat(n) + it }

    private fun graph(kind: String): PipelineGraph {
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
        val r = PsiLoader.load(f).map { it.resource }.first { it.kind == kind }
        return TektonModel.graph(project, TektonModel.pipelineOf(project, r, f)!!, f)
    }

    private fun ports(kind: String): Map<String, Pair<String?, Boolean>> =
        (graph(kind).node("use") as TaskNode).inputs.associate { it.name to (it.literal to it.derived) }

    fun testFilledInValuesArriveWithAnArrow() {
        val layout = GraphLayouter.layout(graph("Pipeline"), ViewOptions(), { t, _ -> t.length * 7 })
        val values = layout.nodes.first { it.node.id == "use" }.ports.associate { it.port.name to it.value }
        assertEquals("← docker.io/app", values["img"])
        assertEquals("= plain", values["lit"])
    }

    fun testPipelineParamsAreFilledIn() {
        assertEquals(mapOf(
            "img" to ("docker.io/app" to true),
            "mixed" to ("docker.io:\$(…)" to true),
            "list" to ("[v1, v2, extra]" to true),
            "all" to ("[v1, v2]" to true),
            "whole" to ("{env: dev}" to true),
            "lit" to ("plain" to false),
            "ws" to ("\$(…)/Dockerfile" to false),
            "only-result" to (null to false),
        ), ports("Pipeline"))
    }

    fun testRunValuesAreFilledIn() {
        assertEquals("quay.io/app" to true, ports("PipelineRun")["img"])
    }
}
