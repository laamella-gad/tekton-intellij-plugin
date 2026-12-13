package com.laamella.tekton.analysis

import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.ide.structure.TektonStructureViewProvider
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile

class GraphTest : BasePlatformTestCase() {
    override fun getTestDataPath() = "src/test/testData"

    private fun load(): Pair<YAMLFile, List<TektonResource>> {
        val f = myFixture.configureByFile("build-and-deploy.yaml") as YAMLFile
        return f to PsiLoader.load(f).map { it.resource }
    }

    private fun graph(): PipelineGraph {
        val (f, rs) = load()
        val p = rs.filterIsInstance<Pipeline>().first()
        return TektonModel.graph(project, p, f)
    }

    fun testLoaderReadsAllResources() {
        val (_, rs) = load()
        assertEquals(listOf("Task", "Task", "Pipeline", "PipelineRun", "PipelineRun", "Pipeline"), rs.map { it.kind })
        val p = rs.filterIsInstance<Pipeline>().first()
        assertEquals(listOf("fetch", "build", "deploy", "scan"), p.tasks.map { it.name })
        assertEquals(listOf("notify"), p.finally.map { it.name })
        assertEquals(ParamType.ARRAY, rs.filterIsInstance<Task>().first { it.name == "build" }.params[1].type)
        val run = rs.filterIsInstance<PipelineRun>().first()
        assertEquals("build-and-deploy-", run.name)
    }

    fun testPortStates() {
        val g = graph()
        val fetch = g.node("fetch") as TaskNode
        assertEquals(PortState.BOUND, fetch.inputs.first { it.name == "url" }.state)
        assertEquals(PortState.DEFAULTED, fetch.inputs.first { it.name == "revision" }.state)
        assertEquals(PortState.UNKNOWN, fetch.inputs.first { it.name == "bogus" }.state)
        val scan = g.node("scan") as TaskNode
        assertEquals(PortState.MISSING_REQUIRED, scan.inputs.first { it.name == "commit" }.state)
        val params = g.node(PARAMS) as PipelineParamsNode
        assertEquals(PortState.UNUSED, params.outputs.first { it.name == "unused" }.state)
    }

    fun testEdgesAndUnresolvedTasks() {
        val g = graph()
        fun has(from: String, fp: String?, to: String, tp: String?, kind: EdgeKind) =
            g.edges.any { it.from == PortRef(from, fp) && it.to == PortRef(to, tp) && it.kind == kind }
        assertTrue(has(PARAMS, "repo-url", "fetch", "url", EdgeKind.PIPELINE_PARAM))
        assertTrue(has("fetch", "commit", "build", "commit", EdgeKind.DATA))
        assertTrue(has("build", "digest", RESULTS, "image", EdgeKind.PIPELINE_RESULT))
        assertTrue(g.edges.any { it.from.node == "build" && it.to.node == "deploy" && it.kind == EdgeKind.RUN_AFTER })
        assertTrue(g.edges.any { it.from.node == PARAMS && it.to.node == "deploy" && it.kind == EdgeKind.WHEN })
        assertTrue(has(WORKSPACES, "shared", "fetch", "output", EdgeKind.WORKSPACE))

        val deploy = g.node("deploy") as TaskNode
        assertTrue(deploy.isUnresolved)
        // A reference to a task that does not exist must not create a node.
        assertNull(g.node("missing-task"))
    }

    fun testPropagatedParamsAreNotUnknown() {
        val (f, rs) = load()
        val run = rs.filterIsInstance<PipelineRun>().single { it.name == "embedded" }
        val g = TektonModel.graph(project, TektonModel.pipelineOf(project, run, f)!!, f)
        val params = g.node(PARAMS) as PipelineParamsNode
        assertEquals(PortState.BOUND, params.outputs.first { it.name == "propagated" }.state)
        assertEquals("b", params.outputs.first { it.name == "propagated" }.literal)
        val inline = g.node("inline") as TaskNode
        assertEquals(PortState.BOUND, inline.inputs.single { it.name == "extra" }.state)
    }

    fun testPropagatedWorkspaces() {
        val (f, rs) = load()
        val p = rs.filterIsInstance<Pipeline>().single { it.name == "propagated-workspace" }
        val g = TektonModel.graph(project, p, f)
        val writer = g.node("writer") as TaskNode
        assertEquals(PortState.BOUND, writer.workspaces.single().state)
        assertTrue(g.edges.any { it.from == PortRef(WORKSPACES, "shared") && it.to == PortRef("writer", "shared") })
    }

    fun testUntangleFollowsConsumerPortOrder() {
        val f = myFixture.addFileToProject("x.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: a
                  taskSpec:
                    results:
                      - name: TEST_OUTPUT
                      - name: STATUS
                    steps:
                      - image: alpine
                - name: b
                  params:
                    - name: lonely
                      value: x
                    - name: status
                      value: ${'$'}(tasks.a.results.STATUS)
                    - name: test_output
                      value: ${'$'}(tasks.a.results.TEST_OUTPUT)
                  taskSpec:
                    params:
                      - name: lonely
                      - name: status
                      - name: test_output
                    steps:
                      - image: alpine
        """.trimIndent()) as YAMLFile
        val g = GraphLayouter.untangle(TektonModel.graph(project, PsiLoader.load(f).single().resource as Pipeline, f))
        assertEquals(listOf("lonely", "status", "test_output"), (g.node("b") as TaskNode).inputs.map { it.name })
        assertEquals(listOf("STATUS", "TEST_OUTPUT"), (g.node("a") as TaskNode).outputs.map { it.name })
    }

    fun testPipelineWorkspacesFollowTheTaskWorkspacesTheyFeed() {
        // from tektoncd-pipeline examples/v1/pipelineruns/optional-workspaces.yaml: the pipeline
        // declares launch, prelaunch; the task binds prelaunch, launch
        val f = myFixture.addFileToProject("ows.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              workspaces:
                - name: launch
                - name: prelaunch
                - name: unused
              tasks:
                - name: run-js
                  workspaces:
                    - name: prelaunch
                      workspace: prelaunch
                    - name: launch
                      workspace: launch
                  taskSpec:
                    workspaces:
                      - name: prelaunch
                      - name: launch
                    steps:
                      - image: node
        """.trimIndent()) as YAMLFile
        val g = GraphLayouter.untangle(TektonModel.graph(project, PsiLoader.load(f).single().resource as Pipeline, f))
        assertEquals(listOf("prelaunch", "launch", "unused"), (g.node(WORKSPACES) as PipelineWorkspacesNode).outputs.map { it.name })
    }

    fun testPipelineParamsFollowTheInputsTheyFeed() {
        val f = myFixture.addFileToProject("ops.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              params:
                - name: first
                - name: second
                - name: unused
              tasks:
                - name: t
                  params:
                    - name: x
                      value: ${'$'}(params.second)
                    - name: y
                      value: ${'$'}(params.first)
                  taskSpec:
                    params:
                      - name: x
                      - name: y
                    steps:
                      - image: alpine
        """.trimIndent()) as YAMLFile
        val g = GraphLayouter.untangle(TektonModel.graph(project, PsiLoader.load(f).single().resource as Pipeline, f))
        assertEquals(listOf("second", "first", "unused"), (g.node(PARAMS) as PipelineParamsNode).outputs.map { it.name })
    }

    fun testUndeclaredPropagatedWorkspacesFollowPipelineOrder() {
        // from tektoncd-pipeline examples/v1/pipelineruns/propagating-workspaces.yaml: the script
        // mentions the workspaces in another order than the pipeline declares them
        val f = myFixture.addFileToProject("ws.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              workspaces:
                - name: shared-data
                - name: recipe-store
                - name: password-vault
              tasks:
                - name: fetch
                  taskSpec:
                    steps:
                      - image: alpine
                        script: cat ${'$'}(workspaces.password-vault.path) ${'$'}(workspaces.recipe-store.path) > ${'$'}(workspaces.shared-data.path)/x
        """.trimIndent()) as YAMLFile
        val g = TektonModel.graph(project, PsiLoader.load(f).single().resource as Pipeline, f)
        assertEquals(listOf("shared-data", "recipe-store", "password-vault"), (g.node("fetch") as TaskNode).workspaces.map { it.name })
    }

    fun testTaskStatusRefsAreEdges() {
        // from tektoncd-pipeline examples/v1/pipelineruns/pipelinerun-task-execution-status.yaml
        val f = myFixture.addFileToProject("status.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: status
            spec:
              tasks:
                - name: task1
                  taskSpec: {steps: [{image: alpine}]}
                - name: task2
                  taskSpec: {steps: [{image: alpine}]}
              finally:
                - name: task3
                  params:
                    - name: task1Status
                      value: "$(tasks.task1.status)"
                  taskSpec:
                    params: [{name: task1Status}]
                    steps: [{image: alpine}]
                - name: task4
                  params:
                    - name: aggregateStatus
                      value: "$(tasks.status)"
                  taskSpec:
                    params: [{name: aggregateStatus}]
                    steps: [{image: alpine}]
                - name: task5
                  when:
                    - input: "$(tasks.task2.reason)"
                      operator: in
                      values: ["Failed"]
                  taskSpec:
                    steps:
                      - image: alpine
                        script: echo $(tasks.task1.status)
        """.trimIndent()) as YAMLFile
        val g = TektonModel.graph(project, PsiLoader.load(f).map { it.resource }.filterIsInstance<Pipeline>().single(), f)
        fun from(to: String, kind: EdgeKind) = g.edges.filter { it.to.node == to && it.kind == kind }.map { it.from }.toSet()
        assertEquals(setOf(PortRef("task1", null)), from("task3", EdgeKind.DATA))
        assertEquals(setOf(PortRef("task1", null), PortRef("task2", null)), from("task4", EdgeKind.DATA)) // all dag tasks, no finally ones
        assertEquals(setOf(PortRef("task2", null)), from("task5", EdgeKind.WHEN))
        assertEquals(setOf(PortRef("task1", null)), from("task5", EdgeKind.DATA))
        assertEquals(PortState.BOUND, (g.node("task3") as TaskNode).inputs.single().state)
    }

    fun testTektonSemanticsFromReview() {
        val f = myFixture.addFileToProject("sem.yaml", """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: ext
            spec:
              params:
                - name: cfg
                  properties:
                    a: {type: string}
                - name: x
              workspaces:
                - name: src
              steps:
                - image: alpine
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              params:
                - name: level
                  default: "1"
              workspaces:
                - name: src
                - name: cache
              tasks:
                - name: a
                  taskSpec:
                    results:
                      - name: out
                    steps:
                      - image: alpine
                - name: inline
                  taskSpec:
                    params:
                      - name: level
                        default: "9"
                    steps:
                      - image: alpine
                        script: echo $(tasks.a.results.out) $(workspaces.cache.path)
                - name: m
                  taskRef:
                    name: ext
                  matrix:
                    include:
                      - name: one
                        params:
                          - name: x
                            value: ${'$'}(tasks.a.results.out)
                  workspaces:
                    - name: src
                - name: custom
                  taskRef:
                    apiVersion: tekton.dev/v1
                    kind: Task
                    name: ext
        """.trimIndent()) as YAMLFile
        val rs = PsiLoader.load(f).map { it.resource }
        assertEquals(ParamType.OBJECT, (rs[0] as Task).params.first { it.name == "cfg" }.type)
        val p = rs[1] as Pipeline
        assertTrue(p.tasks.first { it.name == "custom" }.target is TaskTarget.Custom)
        val g = TektonModel.graph(project, p, f)
        val inline = g.node("inline") as TaskNode
        // A pipeline param of the same name beats the taskSpec default.
        assertEquals(PortState.BOUND, inline.inputs.first { it.name == "level" }.state)
        assertTrue(g.edges.any { it.from.node == PARAMS && it.to == PortRef("inline", "level") })
        // Result refs in an inline task's steps create ordering; used workspaces propagate.
        assertTrue(g.edges.any { it.from.node == "a" && it.to.node == "inline" && it.kind == EdgeKind.DATA })
        assertEquals(PortState.BOUND, inline.workspaces.first { it.name == "cache" }.state)
        // matrix.include params count as passed and create edges; `workspace:` defaults to the name.
        val m = g.node("m") as TaskNode
        assertEquals(PortState.MATRIX, m.inputs.first { it.name == "x" }.state)
        assertTrue(g.edges.any { it.from.node == "a" && it.to == PortRef("m", "x") })
        assertEquals(PortState.BOUND, m.workspaces.first { it.name == "src" }.state)
        assertEquals(listOf("a", "custom"), g.stages()[0].map { it.id })
    }

    fun testPipelineParamValuesShowDefaultsOrRunValues() {
        myFixture.addFileToProject("p.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: vals
            spec:
              params:
                - name: workers
                  default: "2"
                - name: snapshot
              tasks:
                - name: t
                  params:
                    - name: workers
                      value: ${'$'}(params.workers)
                  taskSpec:
                    steps:
                      - image: alpine
        """.trimIndent())
        val run = myFixture.addFileToProject("r.yaml", """
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: r
            spec:
              pipelineRef:
                name: vals
              params:
                - name: workers
                  value: "8"
        """.trimIndent()) as YAMLFile
        val p = TektonModel.pipelineOf(project, PsiLoader.load(run).single().resource, run)!!
        val params = TektonModel.graph(project, p, run).nodes.filterIsInstance<PipelineParamsNode>().single()
        assertEquals("8", params.outputs.single { it.name == "workers" }.literal)
        val layout = GraphLayouter.layout(TektonModel.graph(project, p, run), ViewOptions(), { t, _ -> t.length * 7 })
        val values = layout.nodes.single { it.node is PipelineParamsNode }.ports.associate { it.label to it.value }
        // A value the run passes comes from outside, like any filled-in value.
        assertEquals("← 8", values["workers"])
        assertEquals("= (no default)", values["snapshot"])
    }

    fun testStagesPutFinallyLast() {
        val stages = graph().stages()
        assertEquals(listOf("fetch", "scan"), stages[0].map { it.id }.sorted())
        assertEquals(listOf("build"), stages[1].map { it.id })
        assertEquals(listOf("deploy"), stages[2].map { it.id })
        assertEquals(listOf("notify"), stages.last().map { it.id })
    }

    fun testLayoutNoOverlapsAndLeftToRight() {
        val g = graph()
        val measure = TextMeasure { s, _ -> s.length * 7 }
        for (opts in listOf(ViewOptions(), ViewOptions(true, true, true, true, false), ViewOptions(collapse = true))) {
            val l = GraphLayouter.layout(g, opts, measure)
            val boxes = l.nodes
            for (a in boxes) for (b in boxes) if (a !== b) {
                val overlap = a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h
                assertFalse("${a.node.id} overlaps ${b.node.id} with $opts", overlap)
            }
            fun x(id: String) = boxes.first { it.node.id == id }.x
            assertTrue(x("fetch") < x("build"))
            assertTrue(x("build") < x("deploy"))
            assertTrue(x("deploy") < x("notify"))
            assertTrue(l.width >= boxes.maxOf { it.x + it.w })
            assertTrue(l.edges.all { it.points.size >= 2 })
        }
    }

    fun testOptionalNodesFollowToggles() {
        val g = graph()
        val measure = TextMeasure { s, _ -> s.length * 7 }
        val ids = GraphLayouter.layout(g, ViewOptions(pipelineParams = false, pipelineResults = false, workspaces = false), measure).nodes.map { it.node.id }
        assertFalse(PARAMS in ids || RESULTS in ids || WORKSPACES in ids)
        val all = GraphLayouter.layout(g, ViewOptions(true, true, true, true, false), measure).nodes.map { it.node.id }
        assertTrue(PARAMS in all && RESULTS in all && WORKSPACES in all)
    }

    fun testMovedNodesCarryPortsEdgesAndFinallyBand() {
        val base = GraphLayouter.layout(graph(), ViewOptions(), { t, _ -> t.length * 7 })
        val build = base.nodes.first { it.node.id == "build" }
        val l = base.moved(mapOf("build" to Point(500, 300), "gone" to Point(5, 5), "fetch" to Point(0, 0)))
        val moved = l.nodes.first { it.node.id == "build" }
        assertEquals(build.x + 500, moved.x)
        assertEquals(build.y + 300, moved.y)
        assertEquals(build.ports.map { it.anchorY + 300 }, moved.ports.map { it.anchorY })
        assertEquals("build", l.nodes.last().node.id) // painted on top
        val into = l.edges.first { r -> r.edges.first().let { it.to.node == "build" && it.to.port == "commit" } }
        val commit = moved.ports.first { it.side == PortSide.IN && it.port.name == "commit" }
        assertEquals(Point(commit.anchorX, commit.anchorY), into.points.last())
        assertEquals(2, into.points.size) // waypoints dropped when only one end moved
        assertTrue(l.width >= moved.x + moved.w && l.height >= moved.y + moved.h)
        // Untouched edges are unchanged; no moves give the same layout back.
        val other = base.edges.first { r -> r.edges.none { it.from.node == "build" || it.to.node == "build" } }
        assertTrue(other in l.edges)
        assertSame(base, base.moved(mapOf("gone" to Point(5, 5))))
        // Moving a finally task stretches the band around it.
        val fin = l.moved(mapOf("notify" to Point(0, 900))).let { m -> m.nodes.first { it.node.id == "notify" } to m.finallyBand!! }
        assertTrue(fin.second.y + fin.second.h >= fin.first.y + fin.first.h)
    }

    /** Issue #13: saved moves applied to a changed layout put a node above the canvas, where nothing could reach it. */
    fun testMovesAboveOrLeftOfTheCanvasShiftTheWholeGraph() {
        val base = GraphLayouter.layout(graph(), ViewOptions(), { t, _ -> t.length * 7 })
        val l = base.moved(mapOf("build" to Point(-3000, -2000)))
        assertTrue(l.nodes.all { it.x >= 0 && it.y >= 0 })
        assertTrue(l.nodes.all { it.x + it.w <= l.width && it.y + it.h <= l.height })
        assertTrue(l.edges.flatMap { it.points }.all { it.x in 0..l.width && it.y in 0..l.height })
        assertTrue(l.finallyBand!!.let { it.x >= 0 && it.y >= 0 && it.x + it.w <= l.width && it.y + it.h <= l.height })
        // The arrangement is kept: every other node moved by the same amount.
        val by = base.nodes.filter { it.node.id != "build" }.map { b ->
            l.nodes.first { it.node.id == b.node.id }.let { Point(it.x - b.x, it.y - b.y) }
        }.distinct().single()
        val build = base.nodes.first { it.node.id == "build" }
        val moved = l.nodes.first { it.node.id == "build" }
        assertEquals(Point(build.x - 3000 + by.x, build.y - 2000 + by.y), Point(moved.x, moved.y))
        assertEquals(build.ports.map { it.anchorY - 2000 + by.y }, moved.ports.map { it.anchorY })
    }

    /** Issue #13: the canvas kept the size of the automatic layout when nodes were moved inward. */
    fun testCanvasShrinksToTheMovedNodes() {
        val base = GraphLayouter.layout(graph(), ViewOptions(), { t, _ -> t.length * 7 })
        val margin = base.metrics.margin
        // Everything on one spot, so the canvas must be about as large as the largest node.
        val l = base.moved(base.nodes.associate { it.node.id to Point(40 - it.x, 40 - it.y) })
        val corners = l.edges.flatMap { it.points.drop(1).dropLast(1) }
        assertEquals((l.nodes.map { it.x + it.w } + corners.map { it.x }).max() + margin, l.width)
        assertEquals((l.nodes.map { it.y + it.h } + corners.map { it.y + l.metrics.dummyHeight / 2 }).max() + margin, l.height)
        assertTrue(l.width < base.width)
        assertTrue(l.finallyBand!!.let { it.x >= 0 && it.y >= 0 && it.x + it.w <= l.width && it.y + it.h <= l.height })
        // Cropping removes the space on the left and top too, and keeps the arrangement.
        val away = base.moved(base.nodes.associate { it.node.id to Point(700, 500) }, crop = true)
        assertEquals(base.nodes.map { it.node.id to Point(it.x, it.y) }, away.nodes.map { it.node.id to Point(it.x, it.y) })
        assertEquals(base.width to base.height, away.width to away.height)
        assertEquals(base.finallyBand, away.finallyBand)
    }

    /** Issue #23: a line back to the left was drawn behind its own two nodes. */
    fun testLinesBackToTheLeftGoAroundTheirNodes() {
        val base = GraphLayouter.layout(graph(), ViewOptions(), { t, _ -> t.length * 7 })
        val target = base.nodes.first { it.node.id == "build" }
        val sources = base.edges.filter { it.edges.first().to.node == "build" }.map { it.edges.first().from.node }.toSet()
        assertFalse(sources.isEmpty())
        // Below, above and beside the nodes it depends on; each time to the left of them.
        for (dy in listOf(900, -900, 0)) {
            val l = base.moved(mapOf("build" to Point(-target.x - 600, dy)))
            assertTrue(l.edges.flatMap { it.points }.all { it.x in 0..l.width && it.y in 0..l.height })
            val back = l.edges.filter { it.edges.first().to.node == "build" }
            assertEquals(sources, back.map { it.edges.first().from.node }.toSet())
            for (r in back) {
                val ends = l.nodes.filter { it.node.id == r.edges.first().from.node || it.node.id == "build" }
                for ((a, b) in r.points.zipWithNext()) {
                    assertTrue("horizontal or vertical", a.x == b.x || a.y == b.y)
                    for (n in ends) assertFalse("dy $dy: $a-$b runs behind ${n.node.id}",
                        maxOf(a.x, b.x) > n.x && minOf(a.x, b.x) < n.x + n.w && maxOf(a.y, b.y) > n.y && minOf(a.y, b.y) < n.y + n.h)
                }
            }
            // Every line has its own lane.
            assertEquals(back.size, back.map { it.points[2].y }.distinct().size)
            assertEquals(back.size, back.map { it.points[3].x }.distinct().size)
        }
    }

    fun testIndexFindsResources() {
        load()
        val tasks = TektonResourceIndex.find(project, listOf("Task"), "build")
        assertEquals("build", tasks?.name)
        val all = TektonResourceIndex.all(project, setOf("Pipeline", "PipelineRun")).map { it.resource.name }.sorted()
        assertEquals(listOf("build-and-deploy", "build-and-deploy-", "embedded", "propagated-workspace"), all)
        assertTrue(GlobalSearchScope.allScope(project).contains(myFixture.file.virtualFile))
    }

    fun testStructureView() {
        val (f, _) = load()
        val builder = TektonStructureViewProvider().getStructureViewBuilder(f.fileType, f.virtualFile, project)
            as TreeBasedStructureViewBuilder
        val model = builder.createStructureViewModel(null)
        try {
            val resources = model.root.children.map { (it as StructureViewTreeElement).presentation.presentableText }
            assertEquals(listOf("git-clone", "build", "build-and-deploy", "build-and-deploy-", "embedded", "propagated-workspace"), resources)
            val pipeline = model.root.children[2]
            val groups = pipeline.children.map { it.presentation.presentableText }
            assertEquals(listOf("Params", "Workspaces", "Results", "Tasks", "Finally"), groups)
            val tasks = pipeline.children[3].children.map { it.presentation.presentableText to it.presentation.locationString }
            assertEquals("fetch" to "→ git-clone", tasks[0])
        } finally {
            model.dispose()
        }
    }

    fun testStructureViewIgnoresPlainYaml() {
        val f = myFixture.configureByText("plain.yaml", "foo: bar\n")
        assertNull(TektonStructureViewProvider().getStructureViewBuilder(f.fileType, f.virtualFile, project))
    }
}
