package com.laamella.tekton.analysis

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.ide.lint.TektonNavigation
import com.laamella.tekton.ide.lint.TektonReferencesInspection
import com.laamella.tekton.ide.lint.TektonParamsWorkspacesInspection
import com.laamella.tekton.ide.lint.TektonPipelineStructureInspection
import com.laamella.tekton.ide.lint.TektonDeprecatedApiInspection
import com.laamella.tekton.ide.lint.TektonVariableSyntaxInspection
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.TaskResolver
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLScalar

class LintTest : BasePlatformTestCase() {
    private fun lint(yaml: String): List<Finding> {
        val f = myFixture.configureByText("t.yaml", yaml.trimIndent()) as YAMLFile
        val rs = PsiLoader.load(f).map { it.resource }
        return Lint.check(rs, LintContext(TaskResolver.of(rs))).filter { it.ruleId.startsWith("TKN-S") } // best practices: BestPracticesTest
    }

    private fun List<Finding>.ids() = map { it.ruleId }.toSet()
    private fun List<Finding>.of(id: String) = filter { it.ruleId == id }.map { it.message }

    private val task = """
        apiVersion: tekton.dev/v1
        kind: Task
        metadata:
          name: build
        spec:
          params:
            - name: url
            - name: flags
              type: array
              default: []
          workspaces:
            - name: src
          results:
            - name: digest
            - name: unused
          steps:
            - image: alpine
              script: echo $(params.url) $(params.nope) > $(results.digest.path); ls $(workspaces.other.path)
        ---
    """.trimIndent()

    fun testCleanPipelineHasNoFindings() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              params:
                - name: x
              results:
                - name: r
              steps:
                - image: alpine
                  script: echo $(params.x) > $(results.r.path)
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              params:
                - name: x
              workspaces:
                - name: ws
              tasks:
                - name: a
                  taskRef:
                    name: t
                  params:
                    - name: x
                      value: $(params.x)
                - name: b
                  runAfter: [a]
                  workspaces:
                    - name: ws
                  taskSpec:
                    workspaces:
                      - name: ws
                    steps:
                      - image: alpine
                        script: echo $(tasks.a.results.r) $(params.x) $(workspaces.ws.path)
              finally:
                - name: f
                  taskSpec:
                    steps:
                      - image: alpine
                        script: echo $(tasks.a.status)
              results:
                - name: out
                  value: $(tasks.a.results.r)
        """)
        assertEquals(emptyList<Finding>(), fs)
    }

    fun testTaskScope() {
        val fs = lint(task + "\n")
        assertEquals(listOf("Param 'nope' is not declared"), fs.of("TKN-S005"))
        assertEquals(listOf("Workspace 'other' is not declared; Tekton leaves it unreplaced"), fs.of("TKN-S020"))
        assertEquals(listOf("Result 'unused' is never written"), fs.of("TKN-S014"))
        assertEquals("$(params.nope)", fs.first { it.ruleId == "TKN-S005" }.refText)
    }

    fun testPipelineRules() {
        val fs = lint(task + "\n" + """
            apiVersion: tekton.dev/v1beta1
            kind: Pipeline
            metadata:
              name: Bad_Name
            spec:
              params:
                - name: url
                - name: url
                - name: idle
              workspaces:
                - name: shared
              tasks:
                - name: a
                  taskRef:
                    name: build
                  params:
                    - name: flags
                      value: notAnArray
                    - name: extra
                      value: x
                  workspaces:
                    - name: src
                      workspace: nowhere
                - name: b
                  runAfter: [c, ghost, fin]
                  taskRef:
                    name: missing-task
                  params:
                    - name: v
                      value: $(tasks.a.results.nope) $(tasks.fin.results.x) $(tasks.a.status) $(params.undeclared)
                  when:
                    - input: x
                      operator: equals
                      values: []
                - name: c
                  runAfter: [b]
                  taskRef:
                    name: build
                    kind: ClusterTask
                  taskSpec:
                    steps:
                      - image: alpine
                  matrix:
                    params:
                      - name: url
                        value: single
                  params:
                    - name: url
                      value: $(params.url)
                - name: Upper
                  taskSpec:
                    steps:
                      - image: alpine
              finally:
                - name: fin
                  runAfter: [a]
                  taskSpec:
                    results:
                      - name: x
                        value: done
                    steps:
                      - image: alpine
              results:
                - name: literal
                  value: hello
        """)
        val ids = fs.ids()
        for (id in listOf("TKN-S001", "TKN-S002", "TKN-S003", "TKN-S004", "TKN-S005", "TKN-S006", "TKN-S007",
            "TKN-S008", "TKN-S009", "TKN-S010", "TKN-S011", "TKN-S012", "TKN-S013", "TKN-S014", "TKN-S016",
            "TKN-S017", "TKN-S019")) assertTrue("$id missing in $fs", id in ids)
        assertTrue(fs.of("TKN-S007").containsAll(listOf("Task 'build' has no result 'nope'",
            "Results of finally task 'fin' can only be used in pipeline results", "Task status is only available in finally tasks")))
        assertTrue(fs.of("TKN-S008").containsAll(listOf("No pipeline task 'ghost'", "Cannot run after finally task 'fin'",
            "Finally tasks cannot use runAfter")))
        assertTrue(fs.of("TKN-S009").any { it.startsWith("Tasks form a cycle") })
        assertTrue(fs.of("TKN-S014").contains("Pipeline param 'idle' is never used"))
        assertTrue(fs.of("TKN-S014").contains("Pipeline workspace 'shared' is never used"))
        assertTrue(fs.of("TKN-S006").contains("No pipeline workspace 'nowhere'"))
        assertTrue(fs.of("TKN-S004").contains("Param 'flags' is array but gets string"))
    }

    fun testPipelineRunAndTimeouts() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              generateName: run-
            spec:
              timeouts:
                pipeline: 1h
                tasks: 50m
                finally: 20m
              pipelineSpec:
                params:
                  - name: required
                workspaces:
                  - name: ws
                tasks:
                  - name: a
                    params:
                      - name: x
                        value: $(params.required)
                    workspaces:
                      - name: ws
                    taskSpec:
                      params:
                        - name: x
                      workspaces:
                        - name: ws
                      steps:
                        - image: alpine
                          script: echo $(params.x) $(workspaces.ws.path)
        """)
        assertEquals(setOf("TKN-S015", "TKN-S018"), fs.ids())
        assertEquals(2, fs.of("TKN-S015").size)
        assertEquals(0.0, Lint.parseDuration("0"))
        assertEquals(5400.0, Lint.parseDuration("1h30m"))
        assertNull(Lint.parseDuration("1 hour"))
    }

    fun testObjectParamKeys() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              params:
                - name: git
                  type: object
                  properties:
                    url: {}
                    commit: {}
                - name: loose
                  type: object
                - name: def
                  properties:
                    a: {}
                    b: {}
                  default:
                    a: "1"
              steps:
                - image: alpine
                  script: echo $(params.git.url) $(params.git.commit) $(params.loose.x) $(params.def.a)
            ---
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: run
            spec:
              params:
                - name: repo
                  value:
                    url: https://example.com
              pipelineSpec:
                params:
                  - name: repo
                    type: object
                    properties:
                      url: {}
                      revision: {}
                tasks:
                  - name: partial
                    taskRef:
                      name: t
                    params:
                      - name: git
                        value:
                          url: $(params.repo.url)
                      - name: loose
                        value:
                          x: used
                          anything: x
                  - name: full
                    taskRef:
                      name: t
                    params:
                      - name: git
                        value:
                          url: $(params.repo.url)
                          commit: $(params.repo.revision)
                          extra: ignored
                      - name: loose
                        value: $(params.repo[*])
        """)
        assertEquals(
            setOf(
                "[S004] Param 'git' lacks key(s) 'commit'",
                "[S004] Param 'repo' lacks key(s) 'revision'",
                // Tekton rejects a Task object param without properties (ValidateObjectParamsHaveProperties).
                "[S004] Object param 'loose' needs properties",
            ),
            fs.filter { it.ruleId == "TKN-S004" && it.severity == Severity.ERROR }.map { "[S004] ${it.message}" }.toSet(),
        )
        // Admitted by Tekton; only a run that passes nothing for 'def' fails.
        assertTrue(fs.any { it.severity == Severity.WARNING && it.message == "Default of param 'def' lacks key(s) 'b'; a run must pass them" })
        assertEquals(
            setOf(
                "TKN-S004 WARNING Key 'extra' is not declared in the properties of param 'git', so it is unused",
                "TKN-S014 WEAK Key 'anything' of param 'loose' is never used",
            ),
            fs.filter { "Key '" in it.message }.map { "${it.ruleId} ${it.severity} ${it.message}" }.toSet(),
        )
    }

    /** Valid constructs from tektoncd/pipeline's examples that were reported before. */
    fun testUpstreamExamplesAreClean() {
        val fs = lint("""
            apiVersion: tekton.dev/v1beta1
            kind: StepAction
            metadata:
              name: step-action
            spec:
              image: alpine
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: platform-browsers
            spec:
              params:
                - name: platform
                - name: browser
              workspaces:
                - name: source
              steps:
                - image: alpine
                  script: echo "$(params.platform) $(params.browser)" $(workspaces.source.path)
            ---
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              generateName: recipe-time-
            spec:
              workspaces:
                - name: shared-data
                  emptyDir: {}
                - name: src
                  emptyDir: {}
              pipelineSpec:
                workspaces:
                  - name: src
                tasks:
                  - name: fetch
                    workspaces:
                      - name: shared-data
                    taskSpec:
                      steps:
                        - image: ubuntu
                          script: cat $(workspaces.shared-data.path)/recipe.txt
                  - name: matrixed
                    displayName: "Platform: $(params.platform) with Browser: $(params.browser)"
                    matrix:
                      params:
                        - name: platform
                          value: [linux]
                      include:
                        - name: "Browser: $(params.browser)"
                          params:
                            - name: platform
                              value: mac
                    params:
                      - name: browser
                        value: firefox
                    workspaces:
                      - name: source
                        workspace: src
                    taskRef:
                      name: platform-browsers
                  - name: with-path
                    taskRef:
                      name: platform-browsers
                    params:
                      - name: platform
                        value: $(workspaces.source.path)/x
                      - name: browser
                        value: $(workspaces.nope.path)/x
                    workspaces:
                      - name: source
                        workspace: src
        """)
        assertEquals(
            listOf("TKN-S020 Workspace 'nope' is declared neither by the task nor the pipeline; Tekton leaves it unreplaced"),
            fs.filter { it.severity != Severity.WEAK }.map { "${it.ruleId} ${it.message}" },
        )
        val shell = VarRefs_nearMisses("""echo x > "$(results.digest-${'$'}{i}.path)"""")
        assertEquals(1, shell.size)
        assertTrue(shell[0], shell[0].startsWith("Tekton does not expand shell variables"))
    }

    fun testClusterTaskRefAndResultWithoutValue() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              results:
                - name: commit
              tasks:
                - name: clone
                  taskRef:
                    name: git-clone
                    kind: ClusterTask
        """)
        // Tekton no longer has ClusterTask: S019 says so, and no S001 repeats it.
        assertEquals(listOf("ClusterTask was removed from Tekton Pipelines; use a Task with the cluster resolver"), fs.of("TKN-S019"))
        assertTrue(fs.none { it.ruleId == "TKN-S001" })
        assertEquals(listOf("Pipeline result 'commit' has no value"), fs.of("TKN-S013"))
    }

    fun testStepActions() {
        val fs = lint("""
            apiVersion: tekton.dev/v1beta1
            kind: StepAction
            metadata:
              name: clone
            spec:
              params:
                - name: url
                - name: depth
                  default: "1"
                - name: flags
                  type: array
                  default: []
              image: alpine/git:2.45.2
              args: ["$(params.url)", "$(params.nope)"]
              script: |
                git clone $(params.url)
              command: [sh]
            ---
            apiVersion: tekton.dev/v1beta1
            kind: StepAction
            metadata:
              name: no-image
            spec:
              script: echo hi
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              params:
                - name: repo
              steps:
                - name: ok
                  ref:
                    name: clone
                  params:
                    - name: url
                      value: $(params.repo)
                - name: bad
                  ref:
                    name: clone
                  image: alpine
                  params:
                    - name: extra
                      value: x
                    - name: flags
                      value: not-an-array
                - name: gone
                  ref:
                    name: missing-action
                - name: inline
                  image: alpine
                  params:
                    - name: x
                      value: y
                - name: remote
                  ref:
                    resolver: git
                    params:
                      - name: url
                        value: https://example.com/actions.git
                      - name: pathInRepo
                        value: clone.yaml
        """)
        assertEquals(listOf(
            "A StepAction cannot have both script and command",
            "A StepAction script cannot use params; pass 'url' through env",
            "A StepAction needs an image",
            "A step with ref cannot set 'image'; the StepAction defines it",
            "StepAction 'clone' requires param 'url', which is not passed",
            "StepAction 'clone' declares no param 'extra'",
            "Only a step that uses a StepAction (ref) takes params",
        ), fs.of("TKN-S021"))
        assertEquals(listOf("Param 'nope' is not declared"), fs.of("TKN-S005"))
        assertEquals(listOf("Param 'flags' is array but gets string"), fs.of("TKN-S004"))
        assertEquals(listOf("StepAction 'missing-action' not found in the project or task sources"), fs.of("TKN-S001"))
        assertEquals(LintCategory.PARAMS_WORKSPACES, Lint.categoryOf("TKN-S021"))
        val missing = fs.first { it.ruleId == "TKN-S001" }
        assertEquals("stepaction/missing-action", com.laamella.tekton.sources.Remotes.ignoreKey(missing.unresolved!!.first, false))
    }

    fun testPipelinesInPipelines() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: parent
            spec:
              params:
                - name: repo
              workspaces:
                - name: src
              tasks:
                - name: child
                  pipelineRef:
                    name: child
                  params:
                    - name: extra
                      value: x
                  workspaces:
                    - name: other
                      workspace: src
                - name: embedded
                  pipelineSpec:
                    tasks:
                      - name: t
                        taskSpec:
                          steps:
                            - image: alpine
                              script: echo $(params.repo) $(params.inner) $(params.nope)
                  params:
                    - name: inner
                      value: y
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: child
            spec:
              params:
                - name: url
              workspaces:
                - name: ws
              tasks:
                - name: back
                  pipelineRef:
                    name: parent
                  params:
                    - name: repo
                      value: $(params.url)
                  workspaces:
                    - name: src
                      workspace: ws
        """)
        assertEquals(listOf("Pipeline 'child' requires param 'url', which is not passed"), fs.of("TKN-S002"))
        assertEquals(listOf("Pipeline 'child' declares no param 'extra'"), fs.of("TKN-S003"))
        assertEquals(listOf("Pipeline 'child' needs workspace 'ws', which is not bound", "Pipeline 'child' declares no workspace 'other'"), fs.of("TKN-S006"))
        assertEquals(listOf("Param 'nope' is not declared"), fs.of("TKN-S005"))
        assertEquals(listOf("Pipelines form a cycle: parent → child → parent", "Pipelines form a cycle: child → parent → child"), fs.of("TKN-S022"))
        assertEquals(3, fs.of("TKN-S023").size)
    }

    fun testCustomTasks() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: wait
                  taskRef:
                    apiVersion: wait.testing.tekton.dev/v1beta1
                    kind: Wait
                  params:
                    - name: duration
                      value: 1s
                - name: no-api
                  taskRef:
                    kind: Wait
                - name: no-kind
                  taskRef:
                    apiVersion: example.dev/v1
                    name: x
                - name: bad-api
                  taskRef:
                    apiVersion: v1
                    kind: Wait
                - name: spec
                  taskSpec:
                    apiVersion: example.dev/v1
                    kind: Example
                    spec:
                      field: value
                - name: plain
                  taskRef:
                    name: build
                    kind: Task
        """)
        assertEquals(listOf(
            "Custom task wait.testing.tekton.dev/v1beta1 Wait: runs as a CustomRun; its params and results are not checked",
            "Kind 'Wait' is not Task, so this is a custom task, which needs an apiVersion",
            "A custom task taskRef needs a kind",
            "apiVersion 'v1' must have the form group/version",
            "Custom task example.dev/v1 Example: runs as a CustomRun; its params and results are not checked",
        ), fs.of("TKN-S024"))
        assertEquals(listOf("Task 'build' not found in the project or task sources"), fs.of("TKN-S001"))
        assertEquals(LintCategory.STRUCTURE, Lint.categoryOf("TKN-S024"))
    }

    fun testTriggers() {
        val fs = lint("""
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: build-template
            spec:
              params:
                - name: revision
                - name: url
                  default: https://example.com
                - name: unused
                  default: x
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: PipelineRun
                  metadata:
                    generateName: build-$(tt.params.revision)-
                  spec:
                    pipelineRef:
                      name: $(tt.params.pipeline)
                    params:
                      - name: url
                        value: $(tt.params.url)
                    timeouts:
                      pipeline: soon
                - kind: TaskRun
                - apiVersion: tekton.dev/v1
                  kind: TaskRun
                  metadata:
                    generateName: echo-
                  spec:
                    params:
                      - name: msg
                        value: $(tt.params.url)
                    taskSpec:
                      params:
                        - name: level
                      steps:
                        - image: alpine:3
                          script: echo $(params.msg) $(params.level) $(params.nope)
            ---
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerBinding
            metadata:
              name: push
            spec:
              params:
                - name: revision
                  value: $(body.head_commit.id)
                - name: extra
                  value: $(body.x)
            ---
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: listener
            spec:
              triggers:
                - name: ok
                  bindings:
                    - ref: push
                  template:
                    ref: build-template
                - name: missing
                  bindings:
                    - ref: nowhere
                    - ref: shared
                      kind: ClusterTriggerBinding
                  template:
                    ref: no-template
                - name: inline
                  bindings:
                    - name: url
                      value: $(body.url)
                    - name: url
                      value: $(body.other)
                  template:
                    ref: build-template
                - triggerRef: elsewhere
            ---
            apiVersion: triggers.tekton.dev/v1alpha1
            kind: Trigger
            metadata:
              name: t
            spec:
              bindings:
                - ref: push
                  name: both
              template:
                spec:
                  params:
                    - name: a
                  resourcetemplates:
                    - apiVersion: v1
                      kind: ConfigMap
                      data:
                        a: $(tt.params.a)
                        b: $(tt.params.b)
        """)
        assertEquals(listOf(
            "A resource template needs an apiVersion",
            "Param 'pipeline' is not declared in the TriggerTemplate's params",
            "Template param 'unused' is not used in resourcetemplates",
            "Param 'b' is not declared in the TriggerTemplate's params",
        ), fs.of("TKN-S025"))
        assertEquals(listOf(
            "TriggerTemplate 'build-template' declares no param 'extra'",
            "TriggerTemplate 'no-template' not found in the project",
            "TriggerBinding 'nowhere' not found in the project",
            "ClusterTriggerBinding 'shared' is not in the project; it must exist in the cluster",
            "Param 'url' is bound more than once; the trigger fails",
            "Param 'url' is bound more than once; the trigger fails",
            "Template param 'revision' has no default and no binding provides it; it stays unreplaced",
            "Trigger 'elsewhere' not found in the project",
            "A binding takes ref or name/value, not both",
        ), fs.of("TKN-S027"))
        // S026: the embedded run is linted; its generated name and its pipelineRef come from trigger params.
        assertEquals(listOf("'soon' is not a duration (e.g. 1h30m)"), fs.of("TKN-S018"))
        assertEquals(listOf("Param 'nope' is not declared"), fs.of("TKN-S005"))
        assertEquals(listOf("TaskRun does not pass required param 'level'"), fs.of("TKN-S015"))
        assertFalse(fs.ids().any { it == "TKN-S001" || it == "TKN-S011" || it == "TKN-S028" })
        assertEquals(listOf("triggers.tekton.dev/v1beta1 is the current version of this API"), fs.of("TKN-S019"))
        assertEquals(LintCategory.PARAMS_WORKSPACES, Lint.categoryOf("TKN-S027"))
    }

    fun testUnresolvedRefStates() {
        val f = myFixture.configureByText("u.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: a
                  taskRef:
                    resolver: hub
                    params:
                      - name: name
                        value: git-clone
                - name: b
                  taskRef:
                    name: local-missing
        """.trimIndent()) as YAMLFile
        val rs = PsiLoader.load(f).map { it.resource }
        fun run(why: com.laamella.tekton.model.Unresolved?): List<Finding> {
            val resolver = object : TaskResolver {
                override fun resolve(ref: com.laamella.tekton.model.Ref, wantPipeline: Boolean) = null
                override fun whyNot(ref: com.laamella.tekton.model.Ref, wantPipeline: Boolean) = why
            }
            return Lint.check(rs, LintContext(resolver)).filter { it.ruleId == "TKN-S001" }
        }
        assertEquals(emptyList<Finding>(), run(com.laamella.tekton.model.Unresolved.Pending))
        assertEquals(emptyList<Finding>(), run(com.laamella.tekton.model.Unresolved.Ignored))
        val failed = run(com.laamella.tekton.model.Unresolved.Failed("boom")).map { it.message }
        assertEquals(2, failed.size)
        assertTrue(failed.all { it.endsWith(": boom") })
        assertTrue(failed[0].startsWith("Cannot resolve hub"))
        assertEquals("Task 'local-missing': boom", failed[1])
        val none = run(com.laamella.tekton.model.Unresolved.NoSource)
        assertTrue(none[0].message.startsWith("No task source serves"))
        assertTrue(none.all { it.unresolved != null })
        val plain = run(null)
        assertEquals(1, plain.size) // resolver refs without a reason stay quiet; the by-name ref is reported
        assertTrue(plain[0].message.contains("not found in the project or task sources"))
    }

    private fun VarRefs_nearMisses(s: String) = com.laamella.tekton.model.VarRefs.nearMisses(s, isScript = true).map { it.message }

    fun testNearMissesInScriptsAndParams() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              params:
                - name: url
              steps:
                - image: alpine
                  args: ["${'$'}url", "{{params.url}}"]
                  script: echo ${'$'}url ${'$'}{params.url} $(param.url) $((params.url))
        """)
        val msgs = fs.filter { it.ruleId == "TKN-S028" }
        assertEquals(listOf("\$url", "{{params.url}}", "\${params.url}", "$(param.url)", "$((params.url))"), msgs.map { it.refText })
        assertEquals(Severity.WEAK, msgs.first { it.refText == "\$url" }.severity)
    }

    fun testInspectionsHighlight() {
        myFixture.enableInspections(TektonReferencesInspection(), TektonParamsWorkspacesInspection(),
            TektonPipelineStructureInspection(), TektonDeprecatedApiInspection(), TektonVariableSyntaxInspection())
        myFixture.configureByText("h.yaml", """
            apiVersion: tekton.dev/v1beta1
            kind: Task
            metadata:
              name: t
            spec:
              steps:
                - image: alpine
                  script: echo $(params.nope)
        """.trimIndent())
        val infos = myFixture.doHighlighting()
        val s005 = infos.first { it.description?.contains("[S005]") == true }
        assertEquals("$(params.nope)", myFixture.file.text.substring(s005.startOffset, s005.endOffset))
        assertTrue(infos.any { it.description?.contains("[S019]") == true })
    }

    /** TKN-S030: a ref that two project files define equally well is picked arbitrarily, so it is reported. */
    fun testAmbiguousRefIsAWarning() {
        fun task(name: String) = """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: $name
            spec:
              steps:
                - image: alpine:3
        """.trimIndent()
        myFixture.addFileToProject("a/build.yaml", task("build"))
        myFixture.addFileToProject("b/build.yaml", task("build"))
        // `near` has one copy next to the pipeline, which is the clear choice (Versions.pick prefers shared folders).
        myFixture.addFileToProject("p/near.yaml", task("near"))
        myFixture.addFileToProject("c/near.yaml", task("near"))
        myFixture.enableInspections(TektonReferencesInspection())
        val f = myFixture.addFileToProject("p/pipeline.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: one
                  taskRef:
                    name: build
                - name: two
                  taskRef:
                    name: near
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(f.virtualFile)
        val s030 = myFixture.doHighlighting().filter { it.description?.contains("[S030]") == true }
        assertEquals(1, s030.size)
        assertEquals(com.intellij.lang.annotation.HighlightSeverity.WARNING, s030[0].severity)
        assertEquals("build", myFixture.file.text.substring(s030[0].startOffset, s030[0].endOffset))
        assertTrue(s030[0].description, s030[0].description.contains("defined in 2 files"))
        assertTrue(s030[0].description, s030[0].description.contains("a/build.yaml") && s030[0].description.contains("b/build.yaml"))
    }

    fun testGotoDeclaration() {
        val f = myFixture.configureByText("g.yaml", """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              results:
                - name: r
              steps:
                - image: alpine
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              params:
                - name: x
              tasks:
                - name: a
                  taskRef:
                    name: t
                - name: b
                  runAfter: [a]
                  params:
                    - name: v
                      value: $(tasks.a.results.r) $(params.x)
                  taskRef:
                    name: t
        """.trimIndent()) as YAMLFile
        val text = f.text
        fun goto(needle: String, at: Int = 1): String? {
            val off = text.indexOf(needle) + at
            val scalar = PsiTreeUtil.getParentOfType(f.findElementAt(off), YAMLScalar::class.java, false)!!
            val src = TektonNavigation.target(f, scalar, off) ?: return null
            return text.substring(src.startOffset, src.endOffset) + "@" + text.substring(0, src.startOffset).count { it == '\n' }
        }
        assertEquals("t@3", goto("    name: t", 10))
        assertEquals("a@18", goto("runAfter: [a]", 11))
        assertEquals("r@6", goto("$(tasks.a.results.r)", 3))
        assertEquals("x@16", goto("$(params.x)", 3))
    }

    // ---- Checks audited against Tekton's source (pipeline_validation.go, pipelinerun_validation.go, ...) ----

    private fun List<Finding>.sev(id: String) = filter { it.ruleId == id }.map { "${it.severity} ${it.message}" }

    fun testTimeoutsAsTekton() {
        fun s018(timeouts: String) = lint("""
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: r
            spec:
              timeouts: $timeouts
              pipelineSpec:
                tasks:
                  - name: a
                    taskSpec:
                      steps:
                        - image: alpine:3
        """).of("TKN-S018")
        // The pipeline timeout defaults to 1h.
        assertEquals(listOf("timeouts.tasks exceeds the default pipeline timeout (1h)"), s018("{tasks: 2h}"))
        assertEquals(listOf("timeouts.tasks: no timeout is not allowed when the pipeline timeout is set"), s018("""{pipeline: 1h, tasks: "0"}"""))
        // The sum is checked even when the pipeline has no timeout.
        assertEquals(listOf("timeouts: tasks + finally exceed the pipeline timeout"), s018("""{pipeline: "0", tasks: 1h, finally: 1h}"""))
        assertEquals(listOf("Timeout '-1h' must not be negative"), s018("{pipeline: -1h}"))
        // Valid Go durations.
        assertEquals(emptyList<String>(), s018("{pipeline: .5h, tasks: +10m, finally: 1.m}"))
    }

    fun testVariablePrefixesInPipelineTasks() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              params:
                - name: foo
              tasks:
                - name: a
                  params:
                    - name: x
                      value: $(HOME)/bin $(param.foo) $(context.pipelineRun.name) $(tt.params.y)
                  when:
                    - input: $(foo.bar)
                      operator: in
                      values: [a]
                  taskSpec:
                    params:
                      - name: x
                    steps:
                      - image: alpine:3
                        script: echo $(params.x) $(params.foo)
        """)
        assertEquals(listOf("$(HOME)", "$(param.foo)", "$(foo.bar)"),
            fs.filter { it.ruleId == "TKN-S028" && it.severity == Severity.ERROR }.map { it.refText })
        // The near-miss hint does not repeat the error.
        assertEquals(1, fs.count { it.ruleId == "TKN-S028" && it.refText == "$(param.foo)" })
    }

    fun testWhenMatrixAndStatusAsTekton() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: a
                  when:
                    - input: ""
                      operator: in
                      values: [""]
                    - cel: "'a' == 'a'"
                  params:
                    - name: b
                      value: x
                  matrix:
                    params:
                      - name: p
                        value: [1, 2]
                    include:
                      - name: extra
                        params:
                          - name: b
                            value: y
                  taskSpec:
                    params:
                      - name: b
                      - name: p
                    steps:
                      - image: alpine:3
                        script: echo $(params.b) $(params.p)
              finally:
                - name: f1
                  taskSpec:
                    steps:
                      - image: alpine:3
                - name: f2
                  params:
                    - name: s
                      value: $(tasks.f1.status)
                  taskSpec:
                    params:
                      - name: s
                    steps:
                      - image: alpine:3
                        script: echo $(params.s)
        """)
        assertEquals(listOf("WARNING cel in a when expression needs the enable-cel-in-whenexpression feature flag"), fs.sev("TKN-S016"))
        assertEquals(listOf("Param 'b' is in both params and matrix.include"), fs.of("TKN-S017"))
        assertEquals(listOf("Finally task 'f1' has no status to read; only tasks do"), fs.of("TKN-S007"))
    }

    fun testSeveritiesAsTekton() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              results:
                - name: r
                - name: r
              sidecars:
                - name: sc
                  image: $(params.nope)
              steps:
                - image: alpine:3
                  script: echo $(params.gone) > $(results.r.path)
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: a-name-that-is-longer-than-sixty-three-characters-which-tekton-rejects
            spec:
              workspaces:
                - name: src
              tasks:
                - name: a
                  displayName: build $(params.missing)
                  taskRef:
                    name: t
                  workspaces:
                    - name: src
                - name: child
                  pipelineRef:
                    name: other
            ---
            apiVersion: tekton.dev/v1beta1
            kind: Pipeline
            metadata:
              name: old
            spec:
              resources:
                - name: repo
                  type: git
              tasks:
                - name: a
                  taskRef:
                    name: t
        """)
        assertEquals(listOf("WARNING Duplicate result 'r'"), fs.sev("TKN-S010"))
        assertEquals(setOf(
            "WARNING Param 'nope' is not declared; Tekton leaves it unreplaced",
            "ERROR Param 'gone' is not declared",
            "WARNING Pipeline param 'missing' is not declared; Tekton leaves it unreplaced",
        ), fs.sev("TKN-S005").toSet())
        assertEquals(listOf("ERROR Task 't' declares no workspace 'src'"), fs.sev("TKN-S006"))
        assertEquals(listOf("WARNING Pipelines-in-Pipelines needs the enable-api-fields: alpha feature flag (default: beta, which rejects it)"), fs.sev("TKN-S023"))
        assertTrue(fs.sev("TKN-S019").contains("ERROR PipelineResources were removed; Tekton rejects 'resources'"))
        assertEquals(1, fs.of("TKN-S011").size)
    }

    fun testObjectKeysCompletedByDefaultAndRunParams() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: r
            spec:
              params:
                - name: req
                  value: x
              pipelineSpec:
                params:
                  - name: req
                tasks:
                  - name: a
                    params:
                      - name: o
                        value: {a: z}
                      - name: req
                        value: $(params.req)
                    taskRef:
                      name: t
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              params:
                - name: req
                - name: o
                  properties: {a: {}, b: {}}
                  default: {a: x, b: y}
              steps:
                - image: alpine:3
                  script: echo $(params.o.a) $(params.o.b) $(params.req)
        """)
        assertEquals(emptyList<String>(), fs.of("TKN-S004"))
        assertEquals(emptyList<String>(), fs.of("TKN-S015"))
    }

    /** Spec structure, duplicates and run targets as Tekton's webhook rejects them. */
    fun testSpecStructureAsTekton() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              workspaces:
                - name: src
              steps:
                - name: Build
                  script: echo
                - name: dup
                  image: alpine
                  script: echo
                  command: [sh]
                - name: dup
                  image: alpine
              sidecars:
                - name: side
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: templated
            spec:
              stepTemplate:
                image: alpine
              steps:
                - script: echo
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: nosteps
            spec:
              params:
                - name: p
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: onlyfinally
            spec:
              finally:
                - name: f
                  taskRef:
                    name: templated
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: empty
            spec: {}
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: a
                  taskRef:
                    name: t
                  params:
                    - name: x
                      value: "1"
                    - name: x
                      value: "2"
                  workspaces:
                    - name: src
                      workspace: w
                    - name: src
                      workspace: w
              workspaces:
                - name: w
            ---
            apiVersion: tekton.dev/v1
            kind: PipelineRun
            metadata:
              name: norun
            spec:
              params:
                - name: x
                  value: a
                - name: x
                  value: b
              workspaces:
                - name: w
                  emptyDir: {}
                - name: w
                  emptyDir: {}
            ---
            apiVersion: tekton.dev/v1
            kind: TaskRun
            metadata:
              name: tr
            spec:
              taskRef:
                name: t
              taskSpec:
                steps:
                  - image: alpine
            ---
            apiVersion: tekton.dev/v1
            kind: TaskRun
            metadata:
              name: tr2
            spec:
              taskRef:
                name: t
              workspaces:
                - name: src
                  emptyDir: {}
                - name: other
                  emptyDir: {}
        """)
        assertEquals(
            setOf(
                "ERROR A Task needs steps",
                "ERROR A step needs an image (or a stepTemplate with one)",
                "ERROR A step cannot have both script and command",
                "ERROR A sidecar needs an image",
                "ERROR A Pipeline with finally tasks needs tasks",
                "ERROR A Pipeline spec cannot be empty",
            ),
            fs.sev("TKN-S029").toSet(),
        )
        assertEquals(
            setOf("Duplicate step 'dup'", "Duplicate param 'x'", "Duplicate workspace binding 'src'", "Duplicate workspace 'w'"),
            fs.of("TKN-S010").toSet(),
        )
        assertEquals(3, fs.of("TKN-S010").count { it == "Duplicate param 'x'" || it == "Duplicate workspace 'w'" })
        assertTrue(fs.of("TKN-S011").contains("Step name 'Build' must be a DNS label (lowercase letters, digits and '-', max 63)"))
        assertEquals(
            setOf("A PipelineRun needs pipelineRef or pipelineSpec", "A TaskRun takes taskRef or taskSpec, not both"),
            fs.of("TKN-S012").toSet(),
        )
        assertEquals(listOf("ERROR Task 't' declares no workspace 'other'"), fs.sev("TKN-S015"))
    }

    /** Param declarations, array/object use in steps, result refs and name formats as Tekton checks them. */
    fun testParamTypesAndUsageAsTekton() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              params:
                - name: arr
                  type: array
                - name: obj
                  properties:
                    a: {}
                - name: bad
                  type: list
                - name: mism
                  type: array
                  default: x
                - name: 9lives
                - name: o.k
                  type: object
                  properties:
                    a: {}
              results:
                - name: out
                - name: -bad-
              steps:
                - name: s
                  image: $(params.arr)
                  args: ["$(params.arr[*])", "pre-$(params.arr[*])", "$(params.arr[0])-x"]
                  script: |
                    echo $(params.obj) $(params.obj.a) $(params.obj.b) $(params['9lives'])
                    echo hi > $(results.out.path) > $(results.nope.path)
                    echo > $(step.results.mine.path) > $(step.results.other.path)
                  results:
                    - name: mine
                - name: s2
                  image: alpine
                  script: echo > $(step.results.free.path)
        """)
        assertEquals(
            setOf(
                "Param 'bad' has type 'list'; Tekton allows string, array or object",
                "Param 'mism' is array but its default is string",
                "Array param 'arr' cannot be used in image; use one item, \$(params.arr[0])",
                "Array param 'arr' must stand alone in its args item to expand",
                "Object param 'obj' cannot be used whole here; use a key, \$(params.obj.key)",
                "Object param 'obj' has no key 'b' in its properties",
            ),
            fs.filter { it.ruleId == "TKN-S004" && it.severity == Severity.ERROR }.map { it.message }.toSet(),
        )
        assertEquals(
            setOf("ERROR The Task declares no result 'nope'", "ERROR The step declares no result 'other'"),
            fs.sev("TKN-S007").toSet(),
        )
        assertEquals(
            setOf(
                "WARNING Param name '9lives' is invalid: Tekton allows letters, digits, '-', '_' and '.', starting with a letter or '_'",
                "WARNING Object param name 'o.k' is invalid: Tekton allows letters, digits, '-' and '_', starting with a letter or '_'",
                "WARNING Result name '-bad-' is invalid: Tekton allows letters, digits, '-', '_' and '.', starting and ending with a letter or digit",
            ),
            fs.sev("TKN-S011").toSet(),
        )
    }
}
