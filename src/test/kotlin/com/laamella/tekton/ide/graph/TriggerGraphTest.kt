package com.laamella.tekton.ide.graph

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.EdgeKind
import com.laamella.tekton.analysis.ElementNode
import com.laamella.tekton.analysis.GraphLayouter
import com.laamella.tekton.analysis.PortState
import com.laamella.tekton.analysis.PortSide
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

    /** A graph of each trigger kind (design §8.4); kinds without one get no gutter icon. */
    fun testOtherTriggerKindsAreRoots() {
        graph()
        val file = myFixture.findFileInTempDir("triggers.yaml")
        val psi = psiManager.findFile(file) as YAMLFile
        val res = PsiLoader.load(psi).map { it.resource }
        fun of(kind: String) = TektonModel.triggerGraph(project, res.single { it.kind == kind }, psi)

        fun PipelineGraph.uses(title: String) =
            edges.filter { it.kind == EdgeKind.TRIGGER && it.from.node == el(title).id }.map { node(it.to.node)!!.title }
        val trigger = of("Trigger")
        assertEquals(listOf("push-binding"), trigger.uses("labelled"))
        assertEquals(listOf("build-template"), trigger.uses("push-binding"))
        assertEquals("build-and-deploy", trigger.uses(trigger.uses("build-template").single()).single())

        // Nothing feeds a template on its own, so a param without a default is not marked as missing a value.
        val template = of("TriggerTemplate")
        assertEquals(setOf("TriggerTemplate", "PipelineRun", "Pipeline"), template.nodes.map { (it as ElementNode).kind }.toSet())
        assertEquals(listOf(PortState.BOUND), template.el("build-template").inputs.map { it.state })

        // Every trigger that uses the binding, with its whole chain: the labelled Trigger and the listener's "build".
        val binding = of("TriggerBinding")
        val titles = binding.nodes.map { it.title }
        assertTrue(titles.toString(), titles.containsAll(listOf("labelled", "github-push", "build", "push-binding", "build-template", "build-and-deploy")))
        assertFalse(titles.toString(), "scan" in titles)
        assertEquals(1, titles.count { it == "push-binding" })
        assertEquals(listOf(PortState.BOUND), binding.el("build-template").inputs.map { it.state })

        val provider = ShowGraphLineMarkerProvider()
        fun marked(text: String) = myFixture.configureByText("k${text.hashCode()}.yaml", text).let { f ->
            com.intellij.psi.util.PsiTreeUtil.collectElements(f) { true }.any { provider.getLineMarkerInfo(it) != null }
        }
        for (kind in listOf("Trigger", "TriggerTemplate", "TriggerBinding", "ClusterTriggerBinding", "EventListener"))
            assertTrue(kind, marked("apiVersion: triggers.tekton.dev/v1beta1\nkind: $kind\nmetadata:\n  name: x\n"))
        assertFalse(marked("apiVersion: tekton.dev/v1\nkind: Task\nmetadata:\n  name: x\n"))
        // EventListener files get the text + graph editor too.
        assertTrue(TektonGraphPreviewProvider.isPipelineFile(myFixture.findFileInTempDir("listener.yaml")))
    }

    /** Which Trigger resources a listener and its groups select: pkg/sink/sink.go:362-409 (issue #16). */
    fun testSelectors() {
        fun trigger(name: String, namespace: String?, vararg labels: String) = """
            |apiVersion: triggers.tekton.dev/v1beta1
            |kind: Trigger
            |metadata:
            |  name: $name
            |${namespace?.let { "  namespace: $it" } ?: ""}
            |  labels: {${labels.joinToString(", ")}}
            |spec:
            |  template: {ref: t}
        """.trimMargin()
        val triggers = listOf(
            trigger("own-a", "own", "team: a"),
            trigger("own-b", "own", "team: b", "old: x"),
            trigger("other-a", "other", "team: a"),
            trigger("plain", "own"),
            trigger("nowhere-a", null, "team: a"),
        ).joinToString("\n---\n")

        var n = 0
        fun check(selector: String, text: String?, vararg selected: String, namespace: String = "  namespace: own") {
            // The same selector on the listener itself and on a group.
            fun graph(spec: String): PipelineGraph {
                val f = myFixture.configureByText("sel${n++}.yaml", """
                    |apiVersion: triggers.tekton.dev/v1beta1
                    |kind: EventListener
                    |metadata:
                    |  name: el
                    |$namespace
                    |spec:
                    |$spec
                    |---
                    |$triggers
                """.trimMargin()) as YAMLFile
                val el = PsiLoader.load(f).map { it.resource }.filterIsInstance<EventListener>().single()
                return TektonModel.triggerGraph(project, el, f).also { com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { f.delete() } }
            }
            fun PipelineGraph.selected() = nodes.filterIsInstance<ElementNode>().filter { it.kind == "Trigger" }.map { it.title }.sorted()
            val listener = graph(selector.prependIndent("  "))
            assertEquals(selector, selected.sorted(), listener.selected())
            assertEquals(selector, listOfNotNull(text), listener.el("el").lines)
            val group = graph("  triggerGroups:\n    - name: g\n      triggerSelector:\n" + selector.prependIndent("        "))
            assertEquals(selector, selected.sorted(), group.selected())
            assertEquals(selector, listOf(text ?: "selects no Triggers"), group.el("g").lines)
        }

        // Without matchNames: only with a label selector, and only in the listener's own namespace.
        check("labelSelector: {matchLabels: {team: a}}", "selects team=a", "own-a", "nowhere-a")
        check("labelSelector: {}", "selects all Triggers", "own-a", "own-b", "plain", "nowhere-a")
        check("namespaceSelector: {}", null)
        // A namespace that is not written down is unknown, so it rules nothing out.
        check("labelSelector: {matchLabels: {team: a}}", "selects team=a", "own-a", "other-a", "nowhere-a", namespace = "")

        check("namespaceSelector: {matchNames: ['*']}", "selects all Triggers in all namespaces", "own-a", "own-b", "other-a", "plain", "nowhere-a")
        check("namespaceSelector: {matchNames: [other]}", "selects all Triggers in namespace other", "other-a", "nowhere-a")
        check("namespaceSelector: {matchNames: [other, third]}\nlabelSelector: {matchLabels: {team: b}}", "selects team=b in namespaces other, third")

        check("labelSelector: {matchExpressions: [{key: team, operator: In, values: [b, c]}]}", "selects team in (b, c)", "own-b")
        check("labelSelector: {matchExpressions: [{key: team, operator: NotIn, values: [a]}]}", "selects team notin (a)", "own-b", "plain")
        check("labelSelector: {matchLabels: {team: b}, matchExpressions: [{key: old, operator: Exists}]}", "selects team=b, old", "own-b")
        check("labelSelector: {matchLabels: {team: b}, matchExpressions: [{key: old, operator: DoesNotExist}]}", "selects team=b, !old")
        check("labelSelector: {matchExpressions: [{key: team, operator: DoesNotExist}]}", "selects !team", "plain")
        // An operator Kubernetes doesn't know makes the whole selection fail.
        check("labelSelector: {matchExpressions: [{key: team, operator: Like, values: [a]}]}", "selects team Like (a)")
    }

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
        assertEquals(2, g.edges.count { it.kind == EdgeKind.TRIGGER && it.to.node == g.el("push-binding").id })
        // Core interceptors without params let every event through.
        assertEquals(listOf("github", "cel"), g.el("build").lines)
        assertEquals("Pipeline", g.el("build-and-deploy").resolved?.kind)
    }

    /** A trigger shows what its interceptors check, its service account, and the event fields its bindings read. */
    fun testTriggerShowsChecksAccountAndEventFields() {
        val f = myFixture.configureByText("checks.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: el
            spec:
              triggers:
                - name: t
                  serviceAccountName: deployer
                  interceptors:
                    - ref: {name: github}
                      params:
                        - name: eventTypes
                          value: [push, pull_request]
                        - name: secretRef
                          value: {secretName: gh, secretKey: token}
                        - name: addChangedFiles
                          value: {enabled: true}
                    - name: main only
                      ref: {name: cel}
                      params:
                        - name: filter
                          value: body.ref == 'refs/heads/main'
                        - name: overlays
                          value:
                            - key: short_sha
                              expression: body.after.truncate(7)
                    - ref: {name: cel, kind: NamespacedInterceptor}
                    - cel:
                        filter: "true"
                  bindings:
                    - name: event
                      value: $(header.x-github-event)
                    - name: id
                      value: $(context.eventID)-$(body.after)
                    - name: files
                      value: $(extensions.changed_files)
                    - name: plain
                      value: main
        """.trimIndent()) as YAMLFile
        val el = PsiLoader.load(f).map { it.resource }.filterIsInstance<EventListener>().single()
        val g = TektonModel.triggerGraph(project, el, f)
        val t = g.el("t")
        assertEquals(listOf(
            "github: only if event is push or pull_request and signed with secret gh",
            "cel (main only): only if body.ref == 'refs/heads/main'",
            "cel: only if it accepts the event",
            "cel: only if true",
            "creates runs as deployer",
        ), t.lines)
        // Header names as Triggers makes them canonical; extensions no binding reads are unused.
        assertEquals(listOf(
            "header.X-Github-Event" to PortState.BOUND, "context.eventID" to PortState.BOUND, "body.after" to PortState.BOUND,
            "extensions.changed_files" to PortState.BOUND, "extensions.short_sha" to PortState.UNUSED,
        ), t.outputs.map { it.name to it.state })
        val bindings = g.el("(inline bindings)")
        assertTrue(bindings.passThrough)
        assertEquals(bindings.inputs, bindings.outputs)
        assertEquals(listOf("header.X-Github-Event" to "event", "context.eventID" to "id", "body.after" to "id", "extensions.changed_files" to "files"),
            g.edges.filter { it.kind == EdgeKind.DATA && it.from.node == t.id }.map { it.from.port to it.to.port })
    }

    /** Reported: a template param used in a run's script, not in its params, reached the run's header only. */
    fun testTemplateParamUsedOutsideRunParamsGetsARow() {
        val f = myFixture.configureByText("script.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: tpl
            spec:
              params:
                - name: files
                - name: id
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: TaskRun
                  metadata:
                    generateName: run-$(tt.params.id)-
                  spec:
                    params:
                      - name: p
                        value: $(tt.params.id)
                    taskSpec:
                      params:
                        - name: p
                      steps:
                        - image: ubuntu
                          script: echo "$(tt.params.files) $(tt.params.id)"
        """.trimIndent()) as YAMLFile
        val tpl = PsiLoader.load(f).map { it.resource }.single()
        val g = TektonModel.triggerGraph(project, tpl, f)
        val run = g.el("run-\$(tt.params.id)-")
        // A use outside the run's params is an input row of its own; only the params pass on to the Task.
        assertEquals(listOf("p", "metadata.generateName", "taskSpec.steps.0.script"), run.inputs.map { it.name })
        assertEquals(listOf("p"), run.outputs.map { it.name })
        val script = run.inputs.single { it.name == "taskSpec.steps.0.script" }
        assertEquals(PortState.BOUND, script.state)
        // Only the script's lines that use a param, with references shortened like any other value.
        assertEquals("echo \"\$(…) \$(…)\"", script.literal)
        assertEquals(setOf("id" to "p", "id" to "metadata.generateName", "files" to "taskSpec.steps.0.script", "id" to "taskSpec.steps.0.script"),
            g.edges.filter { it.kind == EdgeKind.DATA && it.from.node == g.el("tpl").id }.map { it.from.port to it.to.port }.toSet())
    }

    fun testParamsFlowThroughPorts() {
        val g = graph()
        val inline = g.el("(inline bindings)").outputs.single()
        assertEquals("revision" to "\$(body.after)", inline.name to inline.literal)
        assertEquals(listOf("revision"), g.el("push-binding").outputs.map { it.name })
        val tpl = g.el("build-template")
        assertTrue(tpl.passThrough)
        assertEquals(listOf("revision"), tpl.inputs.map { it.name })
        assertEquals(tpl.inputs, tpl.outputs)
        assertEquals(PortState.BOUND, tpl.inputs.single().state)
        val run = g.el("build-run-")
        // $(body.after) is only known when the event comes in.
        assertEquals(listOf(Triple("revision", "\$(…)", true)), run.inputs.map { Triple(it.name, it.literal, it.derived) })
        // Reported: run → Pipeline edges all left from the run's header. Each run param is one row with a port on both sides.
        assertTrue(run.passThrough)
        assertEquals(run.inputs, run.outputs)
        assertEquals(listOf("revision"), g.el("build-and-deploy").inputs.map { it.name })
        // binding → template → run → pipeline, port to port; the header edges stay.
        fun data(from: String, to: String) = g.edges.filter { it.kind == EdgeKind.DATA && it.from.node == g.el(from).id && it.to.node == g.el(to).id }
            .map { it.from.port to it.to.port }
        assertEquals(listOf("revision" to "revision"), data("push-binding", "build-template"))
        assertEquals(listOf("revision" to "revision"), data("build-template", "build-run-"))
        assertEquals(listOf("revision" to "revision"), data("build-run-", "build-and-deploy"))
        fun header(from: String, to: String) = g.edges.count { it.kind == EdgeKind.TRIGGER && it.from.node == g.el(from).id && it.to.node == g.el(to).id }
        assertEquals(1, header("push-binding", "build-template"))
        assertEquals(1, header("build-template", "build-run-"))
        assertEquals(1, header("build-run-", "build-and-deploy"))
    }

    fun testValuesKnownBeforeTheEventAreFilledIn() {
        // From tektoncd-triggers examples/v1beta1/cron: literal binding values pass as written (event.go
        // 129-147), over the template defaults (111-160), and replace $(tt.params.x) as text (resource.go 135-153).
        myFixture.addFileToProject("p.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: simple-pipeline
            spec:
              params:
                - name: message
                - name: contenttype
                - name: git-revision
                - name: git-url
              tasks: []
            ---
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerBinding
            metadata:
              name: cron-binding
            spec:
              params:
              - name: gitrevision
                value: main
              - name: gitrepositoryurl
                value: https://github.com/tektoncd/triggers
              - name: contenttype
                value: $(header.Content-Type)
            ---
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: pipeline-template
            spec:
              params:
              - name: gitrevision
                default: main
              - name: gitrepositoryurl
              - name: message
                default: This is the default message
              - name: contenttype
                default: text/plain
              resourcetemplates:
              - apiVersion: tekton.dev/v1beta1
                kind: PipelineRun
                metadata:
                  generateName: simple-pipeline-run-
                spec:
                  pipelineRef:
                    name: simple-pipeline
                  params:
                  - name: message
                    value: $(tt.params.message)
                  - name: contenttype
                    value: $(tt.params.contenttype)
                  - name: git-revision
                    value: $(tt.params.gitrevision)
                  - name: git-url
                    value: url=$(tt.params.gitrepositoryurl)
        """.trimIndent())
        val f = myFixture.configureByText("el.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: cron-listener
            spec:
              triggers:
                - name: cron-trig
                  bindings:
                  - ref: cron-binding
                  template:
                    ref: pipeline-template
        """.trimIndent()) as YAMLFile
        val g = TektonModel.triggerGraph(project, PsiLoader.load(f).map { it.resource }.filterIsInstance<EventListener>().single(), f)
        fun values(title: String) = g.el(title).inputs.associate { it.name to (it.literal to it.derived) }
        assertEquals(mapOf(
            "gitrevision" to ("main" to true),
            "gitrepositoryurl" to ("https://github.com/tektoncd/triggers" to true),
            "message" to ("This is the default message" to false),
            "contenttype" to ("\$(…)" to true),
        ), values("pipeline-template"))
        val filled = mapOf(
            "message" to ("This is the default message" to true),
            "contenttype" to ("\$(…)" to true),
            "git-revision" to ("main" to true),
            "git-url" to ("url=https://github.com/tektoncd/triggers" to true),
        )
        assertEquals(filled, values("simple-pipeline-run-"))
        assertEquals(filled, values("simple-pipeline"))
        // The box shortens $(header.Content-Type); the info panel shows it in full.
        val tpl = g.el("pipeline-template").id
        val info = InfoText.of(g, Selection.OfPort(tpl, "contenttype", PortSide.IN, false))
        assertTrue(info, info.contains("\$(header.Content-Type)"))
        val run = InfoText.of(g, Selection.OfPort(g.el("simple-pipeline-run-").id, "contenttype", PortSide.IN, false))
        assertTrue(run, run.contains("\$(header.Content-Type)"))
    }

    fun testTemplateParamStates() {
        // event.go applyEventValuesToParams: defaults first, binding values by name over them;
        // a param with neither stays unreplaced (sink.go logs it).
        myFixture.addFileToProject("t.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: tpl
            spec:
              params:
                - name: bound
                - name: defaulted
                  default: main
                - name: missing
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: PipelineRun
                  metadata:
                    name: run-$(tt.params.missing)
                  spec:
                    pipelineSpec:
                      tasks: []
                    params:
                      - name: a
                        value: $(tt.params.bound)-$(tt.params.defaulted)
        """.trimIndent())
        val f = myFixture.configureByText("el.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: el
            spec:
              triggers:
                - name: t
                  bindings:
                    - name: bound
                      value: $(body.x)
                  template:
                    ref: tpl
        """.trimIndent()) as YAMLFile
        val g = TektonModel.triggerGraph(project, PsiLoader.load(f).map { it.resource }.filterIsInstance<EventListener>().single(), f)
        val tpl = g.el("tpl")
        assertEquals(listOf(
            Triple("bound", PortState.BOUND, "\$(…)"),
            Triple("defaulted", PortState.DEFAULTED, "main"),
            // Accepted by Triggers, only logged (sink.go 443-445): a warning, not an error.
            Triple("missing", PortState.NO_VALUE, null),
        ), tpl.inputs.map { Triple(it.name, it.state, it.literal) })
        // The default is the value the template passes on (event.go 111-160): that output is bound.
        assertEquals(listOf("bound" to PortState.BOUND, "defaulted" to PortState.BOUND, "missing" to PortState.NO_VALUE),
            tpl.outputs.map { it.name to it.state })
        val run = g.el("run-$(tt.params.missing)").id
        // Two uses in param a's value link to that port; the use in the name links to a row of its own.
        assertEquals(setOf("bound" to "a", "defaulted" to "a", "missing" to "metadata.name"),
            g.edges.filter { it.kind == EdgeKind.DATA && it.from.node == tpl.id && it.to.node == run }.map { it.from.port to it.to.port }.toSet())
    }

    fun testTriggerNodesShowProblemsLikeTasks() {
        myFixture.addFileToProject("t.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: tpl
            spec:
              params:
                - name: used
                - name: missing
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: PipelineRun
                  metadata:
                    generateName: run-
                  spec:
                    pipelineSpec:
                      params:
                        - name: declared
                      tasks: []
                    params:
                      - name: declared
                        value: $(tt.params.used)
                      - name: extra
                        value: x
        """.trimIndent())
        val f = myFixture.configureByText("el.yaml", """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: el
            spec:
              triggers:
                - name: t
                  bindings:
                    - name: used
                      value: a
                    - name: spare
                      value: b
                  template:
                    ref: tpl
        """.trimIndent()) as YAMLFile
        val g = TektonModel.triggerGraph(project, PsiLoader.load(f).map { it.resource }.filterIsInstance<EventListener>().single(), f)
        // Extra params are accepted (Triggers keeps them unused, Pipelines ignores them): warnings, as for a task.
        assertEquals(mapOf("used" to PortState.BOUND, "spare" to PortState.UNKNOWN),
            g.el("(inline bindings)").outputs.associate { it.name to it.state })
        assertEquals(Severity.WARNING, g.el("(inline bindings)").severity)
        assertEquals(mapOf("declared" to PortState.BOUND, "extra" to PortState.UNKNOWN),
            g.el("run-").inputs.associate { it.name to it.state })
        assertEquals(Severity.WARNING, g.el("tpl").severity)
        // A value that is not there reads the same as on a pipeline param.
        val layout = GraphLayouter.layout(g, ViewOptions(), { t, _ -> t.length * 7 })
        val tpl = layout.nodes.single { it.node.title == "tpl" }.ports.filter { it.side == PortSide.IN }.associate { it.label to it.value }
        assertEquals("= (no default)", tpl["missing"])
        assertEquals("← a", tpl["used"])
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
