package com.laamella.tekton.analysis

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.TaskResolver
import org.jetbrains.yaml.psi.YAMLFile

class BestPracticesTest : BasePlatformTestCase() {
    private fun lint(yaml: String): List<Finding> {
        val f = myFixture.configureByText("t.yaml", yaml.trimIndent()) as YAMLFile
        val rs = PsiLoader.load(f).map { it.resource }
        return Lint.check(rs, LintContext(TaskResolver.of(rs))).filter { it.ruleId.startsWith("TKN-B") }
    }

    private fun List<Finding>.of(id: String) = filter { it.ruleId == id }.map { it.message }

    /** A Task that follows every rule. */
    private val clean = """
        apiVersion: tekton.dev/v1
        kind: Task
        metadata:
          name: build
        spec:
          description: Builds.
          params:
            - name: url
              description: Repository.
            - name: token-secret-name
              description: Name of the Secret with the token.
          stepTemplate:
            computeResources:
              requests: {cpu: 100m}
            securityContext:
              runAsNonRoot: true
          steps:
            - name: a
              image: alpine:3.20@sha256:0000000000000000000000000000000000000000000000000000000000000000
              env:
                - name: URL
                  value: $(params.url)
              script: |
                #!/usr/bin/env bash
                set -euo pipefail
                echo "${'$'}URL"
                git clone "${'$'}URL"
            - name: b
              image: $(params.url)
              script: |
                echo one
                echo two
    """

    fun testCleanTaskHasNoFindings() {
        assertEquals(emptyList<String>(), lint(clean).map { "${it.ruleId} ${it.message}" })
    }

    fun testImagesSecurityScripts() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
              namespace: ci
            spec:
              params:
                - name: gitPassword
                - name: API_KEY
                - name: github-token-secret
                - name: rox_api_token
                  description: Secret containing the API token
              sidecars:
                - name: docker
                  image: docker:dind
                  securityContext:
                    privileged: true
              steps:
                - name: a
                  image: alpine
                  securityContext:
                    runAsUser: 0
                  script: |
                    #!/bin/bash
                    echo $(params.gitPassword)
                    false
                - name: b
                  image: ubuntu:latest
                  computeResources:
                    limits: {memory: 1Gi}
                  script: |
                    #!/bin/sh -ex
                    echo ok
                    echo ghp_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
        """)
        assertEquals(listOf("Image 'alpine' has no tag, so it means :latest; pin a version", "Image 'ubuntu:latest' uses :latest; pin a version"), fs.of("TKN-B001"))
        assertEquals(listOf("Image 'docker:dind' is not pinned by digest (@sha256:…)"), fs.of("TKN-B002"))
        assertEquals(listOf("Steps a without computeResources, and no stepTemplate default").map { it.replace("Steps", "Step") }, fs.of("TKN-B003"))
        assertEquals(listOf("Privileged container"), fs.of("TKN-B004"))
        assertEquals(listOf("Runs as root (runAsUser: 0)"), fs.of("TKN-B013"))
        assertEquals(Severity.WEAK, fs.single { it.ruleId == "TKN-B013" }.severity)
        assertEquals(Severity.WEAK, fs.single { it.ruleId == "TKN-B010" }.severity)
        assertEquals(listOf(
            "Looks like a hard-coded GitHub token; use a Secret",
            "Param 'API_KEY' looks like a secret; params are visible in the run, use a Secret (workspace or env secretKeyRef)",
            "Param 'gitPassword' looks like a secret; params are visible in the run, use a Secret (workspace or env secretKeyRef)",
        ), fs.of("TKN-B005").sorted())
        assertEquals(1, fs.of("TKN-B007").size) // step a only: b has -e on the shebang
        assertEquals("#!/bin/bash", fs.single { it.ruleId == "TKN-B007" }.refText)
        assertEquals(listOf("Task has a hard-coded namespace; leave it out and apply with -n"), fs.of("TKN-B008"))
        assertEquals("$(params.gitPassword)", fs.single { it.ruleId == "TKN-B010" }.refText)
        assertEquals(LintCategory.BEST_PRACTICES, fs.first { it.ruleId == "TKN-B001" }.category)
    }

    fun testSecretNames() {
        val yes = listOf("password", "gitPassword", "API_KEY", "apiKey", "github-token", "PRIVATE_KEY", "clientSecret", "registry_passwd")
        val no = listOf("token-secret-name", "GITHUB_TOKEN_SECRET_KEY", "password-secret", "tokenPath", "ssh-key", "pwd", "secret", "apikey-file", "keyword", "tokenizer", "token_expiration_minutes")
        yes.forEach { assertTrue(it, BestPractices.looksLikeSecret(it)) }
        no.forEach { assertFalse(it, BestPractices.looksLikeSecret(it)) }
    }

    fun testWorkspaceRacesAndInlineSize() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: writer
            spec:
              workspaces:
                - name: out
              steps:
                - name: s
                  image: alpine:3
                  script: echo
            ---
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: reader
            spec:
              workspaces:
                - name: out
                  readOnly: true
              steps:
                - name: s
                  image: alpine:3
                  script: echo
            ---
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              workspaces:
                - name: shared
              tasks:
                - name: fetch
                  taskRef: {name: writer}
                  workspaces: [{name: out, workspace: shared}]
                - name: a
                  runAfter: [fetch]
                  taskRef: {name: writer}
                  workspaces: [{name: out, workspace: shared}]
                - name: b
                  runAfter: [fetch]
                  taskRef: {name: writer}
                  workspaces: [{name: out, workspace: shared}]
                - name: c
                  runAfter: [fetch]
                  taskRef: {name: reader}
                  workspaces: [{name: out, workspace: shared}]
                - name: d
                  runAfter: [fetch]
                  taskRef: {name: writer}
                  workspaces: [{name: out, workspace: shared, subPath: d}]
                - name: e
                  runAfter: [fetch]
                  taskRef: {name: writer}
                  workspaces: [{name: out, workspace: shared, subPath: e}]
                - name: f
                  runAfter: [a]
                  params:
                    - name: x
                      value: $(tasks.b.results.r)
                  taskSpec:
                    steps:
                      - {name: s1, image: alpine:3}
                      - {name: s2, image: alpine:3}
                      - {name: s3, image: alpine:3}
                      - {name: s4, image: alpine:3}
                      - {name: s5, image: alpine:3}
                      - {name: s6, image: alpine:3}
        """)
        // a/b race; d and e have distinct subPaths but each races with a and b (no subPath); c is readOnly; f is after a and b.
        assertEquals(listOf(
            "Tasks 'a' and 'b'", "Tasks 'a' and 'd'", "Tasks 'a' and 'e'", "Tasks 'b' and 'd'", "Tasks 'b' and 'e'",
        ), fs.of("TKN-B006").map { it.substringBefore(" may run") }.sorted())
        assertEquals(listOf("Embedded taskSpec has 6 steps; consider a separate Task"), fs.of("TKN-B011"))
        assertEquals(Severity.INFO, fs.first { it.ruleId == "TKN-B011" }.severity)
    }

    fun testDuplicatedTriggers() {
        fun template(name: String, pipeline: String, timeout: String) = """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: TriggerTemplate
            metadata:
              name: $name
            spec:
              params:
                - name: revision
              resourcetemplates:
                - apiVersion: tekton.dev/v1
                  kind: PipelineRun
                  metadata:
                    generateName: run-
                  spec:
                    pipelineRef:
                      name: $pipeline
                    timeouts:
                      pipeline: $timeout
                    params:
                      - name: revision
                        value: $(tt.params.revision)
            ---
        """.trimIndent()
        val fs = lint(template("build", "build", "1h") + "\n" + template("deploy", "deploy", "1h") + "\n" +
            template("scan", "scan-pipeline", "1h").replace("revision", "rev") + "\n" + """
            apiVersion: triggers.tekton.dev/v1beta1
            kind: EventListener
            metadata:
              name: listener
            spec:
              triggers:
                - name: build
                  interceptors:
                    - ref: {name: cel}
                      params:
                        - name: filter
                          value: header.match('X-GitHub-Event', 'push')
                  bindings:
                    - name: revision
                      value: $(body.after)
                  template:
                    ref: build
                - name: deploy
                  interceptors:
                    - name: push only
                      params:
                        - value: header.match('X-GitHub-Event', 'push')
                          name: filter
                      ref: {name: cel}
                  bindings:
                    - value: $(body.after)
                      name: revision
                  template:
                    ref: deploy
                - name: scan
                  bindings:
                    - name: rev
                      value: $(body.after)
                  template:
                    ref: scan
        """.trimIndent())
        assertEquals(listOf(
            "Trigger 'build' has the same inline bindings as 'deploy'; a shared TriggerBinding avoids the copies",
            "Trigger 'deploy' has the same inline bindings as 'build'; a shared TriggerBinding avoids the copies",
            "Trigger 'build' has the same interceptors as 'deploy'; a triggerGroup can run them once for all",
            "Trigger 'deploy' has the same interceptors as 'build'; a triggerGroup can run them once for all",
            "TriggerTemplate 'build' differs only in resourcetemplates.0.spec.pipelineRef.name ('build' vs 'deploy') from 'deploy'; one template with params could serve both",
            "TriggerTemplate 'deploy' differs only in resourcetemplates.0.spec.pipelineRef.name ('deploy' vs 'build') from 'build'; one template with params could serve both",
        ), fs.of("TKN-B012").take(6))
        assertEquals(listOf(
            "PipelineRuns in TriggerTemplates 'build' and 'scan' repeat the same timeouts; Pipeline param defaults or kustomize can hold it once",
            "PipelineRuns in TriggerTemplates 'scan' and 'build' repeat the same timeouts; Pipeline param defaults or kustomize can hold it once",
            "PipelineRuns in TriggerTemplates 'deploy' and 'scan' repeat the same timeouts; Pipeline param defaults or kustomize can hold it once",
            "PipelineRuns in TriggerTemplates 'scan' and 'deploy' repeat the same timeouts; Pipeline param defaults or kustomize can hold it once",
        ), fs.of("TKN-B012").drop(6))
    }

    fun testOneInspectionPerRule() {
        val eps = com.intellij.codeInspection.LocalInspectionEP.LOCAL_INSPECTION.extensionList.filter { it.groupDisplayName == "Best practices" }
        assertEquals(13, eps.size)
        eps.forEach { assertNotNull(it.shortName, com.intellij.codeInspection.ex.LocalInspectionToolWrapper(it).loadDescription()) }
        // The profile's level decides: B013 defaults to weak warning, B004 to warning.
        myFixture.enableInspections(com.laamella.tekton.ide.lint.TektonRunsAsRootInspection(), com.laamella.tekton.ide.lint.TektonPrivilegedInspection())
        myFixture.configureByText("s.yaml", """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              name: t
            spec:
              steps:
                - name: a
                  image: alpine:3
                  securityContext:
                    runAsUser: 0
                    privileged: true
        """.trimIndent())
        val hs = myFixture.doHighlighting().filter { it.description?.startsWith("[B0") == true || it.description?.startsWith("[B1") == true }
            .associate { it.description!!.substring(1, 5) to it.severity }
        assertEquals(mapOf("B013" to com.intellij.lang.annotation.HighlightSeverity.WEAK_WARNING,
            "B004" to com.intellij.lang.annotation.HighlightSeverity.WARNING), hs)
    }

    fun testDescriptions() {
        val fs = lint("""
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              params:
                - name: x
              tasks: []
        """)
        assertEquals(listOf("Param 'x' has no description", "Pipeline has no description"), fs.of("TKN-B009").sorted())
    }

    /** Task-wide findings of a TaskRun's taskSpec go on the TaskRun's name, not over the whole spec. */
    fun testTaskRunSpecFindingsOnName() {
        val yaml = """
            apiVersion: tekton.dev/v1
            kind: TaskRun
            metadata:
              name: run-it
            spec:
              taskSpec:
                steps:
                  - name: a
                    image: alpine
        """.trimIndent()
        val f = lint(yaml).single { it.ruleId == "TKN-B003" }
        assertEquals("run-it", yaml.substring(f.source.startOffset, f.source.endOffset))
    }
}
