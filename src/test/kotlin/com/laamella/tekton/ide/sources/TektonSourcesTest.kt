package com.laamella.tekton.ide.sources

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.model.ParamValue
import com.laamella.tekton.model.Ref
import com.laamella.tekton.model.SourceRef
import com.laamella.tekton.model.Value
import com.laamella.tekton.model.Unresolved
import com.laamella.tekton.sources.Source
import com.laamella.tekton.sources.SourceType
import java.nio.file.Files

class TektonSourcesTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            ProjectSourcesSettings.getInstance(project).update(emptyList(), emptyList())
        } finally {
            super.tearDown()
        }
    }

    private fun waitUntil(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "Timed out waiting for $what" }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    fun testDirectorySourceResolvesByNameAndVersion() {
        val root = Files.createTempDirectory("tasks")
        for (v in listOf("0.1", "0.2")) {
            Files.createDirectories(root.resolve("task/clone/$v")).resolve("clone.yaml").let {
                Files.writeString(it, """
                    apiVersion: tekton.dev/v1
                    kind: Task
                    metadata:
                      name: clone
                      labels:
                        app.kubernetes.io/version: "$v"
                    spec:
                      steps: []
                """.trimIndent())
            }
        }
        ProjectSourcesSettings.getInstance(project).update(listOf(Source(SourceType.DIR, root.toString())), emptyList())
        val sources = TektonSources.getInstance(project)
        sources.refresh()
        val ref = Ref.Local("clone", null, SourceRef.NONE)
        assertEquals(Unresolved.Pending, sources.resolveLocal(ref, false).why)
        waitUntil("scan") { sources.resolveLocal(ref, false).resource != null }
        assertEquals("0.2", sources.resolveLocal(ref, false).resource?.version)
        assertEquals("0.1", sources.resolveLocal(Ref.Local("clone", null, SourceRef.NONE, "0.1"), false).resource?.version)
        assertNull(sources.resolveLocal(Ref.Local("other", null, SourceRef.NONE), false).why)

        // The model's resolver falls back to the directory source for a pipeline in the project.
        val file = myFixture.configureByText("p.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: p
            spec:
              tasks:
                - name: c
                  taskRef:
                    name: clone
        """.trimIndent())
        val resolver = TektonModel.resolver(project, file)
        assertNotNull(resolver.resolve(ref, false))
    }

    fun testShadowedSources() {
        fun dir(): java.nio.file.Path {
            val root = Files.createTempDirectory("tasks")
            Files.writeString(root.resolve("clone.yaml"), "apiVersion: tekton.dev/v1\nkind: Task\nmetadata:\n  name: clone\nspec:\n  steps: []\n")
            return root
        }
        val a = Source(SourceType.DIR, dir().toString())
        val b = Source(SourceType.DIR, dir().toString())
        val url = Source(SourceType.URL, "https://raw.example/")
        ProjectSourcesSettings.getInstance(project).update(listOf(a, b, url), emptyList())
        val sources = TektonSources.getInstance(project)
        sources.refresh()
        val ref = Ref.Local("clone", null, SourceRef.NONE)
        waitUntil("scan") { sources.resolveLocal(ref, false).resource != null && sources.alsoIn(ref, false, "").size == 2 }
        val found = sources.resolveLocal(ref, false).resource!!
        assertTrue(found.source.file, found.source.file.contains(a.location))
        assertEquals(listOf(b), sources.alsoIn(ref, false, found.source.file))
        // Found in the project: every source that has it is shadowed.
        assertEquals(listOf(a, b), sources.alsoIn(ref, false, "file:///elsewhere/clone.yaml"))
        // Remote sources count without fetching.
        val http = Ref.Resolver("http", listOf(com.laamella.tekton.model.ParamValue("url",
            com.laamella.tekton.model.Value.Str("https://raw.example/clone.yaml", SourceRef.NONE), SourceRef.NONE)), SourceRef.NONE)
        assertEquals(listOf(url), sources.alsoIn(http, false, "file:///elsewhere/clone.yaml"))
        assertEquals(emptyList<Source>(), sources.alsoIn(http, false, "file://" + TektonSources.cacheRoot().resolve("x/clone.yaml")))
    }

    /** The headless dialog peer has no content pane, so build the (protected) center panel directly. */
    private fun typeCombo(d: SourceDialog): javax.swing.JComboBox<*> {
        val center = SourceDialog::class.java.getDeclaredMethod("createCenterPanel").apply { isAccessible = true }.invoke(d) as javax.swing.JComponent
        return com.intellij.util.ui.UIUtil.findComponentOfType(center, com.intellij.openapi.ui.ComboBox::class.java)!!
    }

    /** Reported: the quick fix for a by-name ref offered a Git source, which can never serve it. */
    fun testQuickFixDialogLocksTheTypeThatCanServeTheRef() {
        val http = Ref.Resolver("http", listOf(ParamValue("url", Value.Str("https://raw.example/t/clone.yaml", SourceRef.NONE), SourceRef.NONE)), SourceRef.NONE)
        val cases = listOf(
            Ref.Local("git-clone", null, SourceRef.NONE) to SourceType.DIR,
            http to SourceType.URL,
            Ref.Resolver("cluster", emptyList(), SourceRef.NONE) to SourceType.DIR,
        )
        for ((ref, type) in cases) {
            val d = SourceDialog.forRef(project, ref, false)
            assertEquals(type, d.source.type)
            assertFalse("type locked for $ref", typeCombo(d).isEnabled)
            com.intellij.openapi.util.Disposer.dispose(d.disposable)
        }
    }

    fun testDialogsBuild() {
        for (askScope in listOf(true, false)) {
            val d = SourceDialog(project, Source(SourceType.URL, "https://raw.example/"), askScope, "Add")
            assertEquals(Source(SourceType.URL, "https://raw.example/"), d.source)
            assertFalse(d.global)
            com.intellij.openapi.util.Disposer.dispose(d.disposable)
        }
        for (askScope in listOf(true, false)) {
            val d = SourceDialog(project, Source(SourceType.URL, "https://raw.example/"), askScope, "Add")
            assertTrue(typeCombo(d).isEnabled)
            com.intellij.openapi.util.Disposer.dispose(d.disposable)
        }
        val i = IgnoreDialog(project, listOf("task/x", "task/*"))
        assertEquals("task/x", i.value)
        com.intellij.openapi.util.Disposer.dispose(i.disposable)
    }

    private fun httpRef(url: String) =
        Ref.Resolver("http", listOf(ParamValue("url", Value.Str(url, SourceRef.NONE), SourceRef.NONE)), SourceRef.NONE)

    /** Issue #15: a URL that isn't valid failed with an exception nobody handled, so the ref stayed pending for ever. */
    fun testMalformedUrlIsReportedAsFailed() {
        ProjectSourcesSettings.getInstance(project).update(listOf(Source(SourceType.URL, "https://raw.example")), emptyList())
        val sources = TektonSources.getInstance(project)
        sources.refresh()
        for (url in listOf("https://raw.example/{{ revision }}/clone.yaml", "https://raw.example/my task.yaml")) {
            assertEquals(Unresolved.Pending, sources.resolveRemote(httpRef(url), false).why)
            waitUntil("failure of $url") { sources.resolveRemote(httpRef(url), false).why is Unresolved.Failed }
            val why = sources.resolveRemote(httpRef(url), false).why as Unresolved.Failed
            assertTrue(why.message, why.message.contains("Not a valid URL"))
        }
    }

    /** Issue #15: cancelling lost the ref being fetched; it stayed pending until the IDE restarted. */
    fun testCancelledFetchIsReportedAsFailed() {
        ProjectSourcesSettings.getInstance(project).update(listOf(Source(SourceType.URL, "https://raw.example")), emptyList())
        val sources = TektonSources.getInstance(project)
        sources.refresh()
        // The fetch announces itself before the first request: cancel it there.
        project.messageBus.connect(testRootDisposable).subscribe(com.intellij.notification.Notifications.TOPIC,
            object : com.intellij.notification.Notifications {
                override fun notify(notification: com.intellij.notification.Notification) {
                    com.intellij.openapi.progress.ProgressManager.getInstance().progressIndicator?.cancel()
                }
            })
        // Malformed, so that nothing is contacted should the cancel not work.
        val refs = listOf("a", "b").map { httpRef("https://raw.example/{{ $it }}.yaml") }
        refs.forEach { assertEquals(Unresolved.Pending, sources.resolveRemote(it, false).why) }
        for (ref in refs) {
            waitUntil("cancel") { sources.resolveRemote(ref, false).why is Unresolved.Failed }
            assertEquals("fetching was cancelled", (sources.resolveRemote(ref, false).why as Unresolved.Failed).message)
        }
    }

    /** Issue #15: the Test button showed an internal error for a location that isn't a valid URL. */
    fun testTestButtonReportsAMalformedLocation() {
        val d = SourceDialog(project, Source(SourceType.URL, "https://raw.example/my tasks"), false, "Add")
        try {
            val center = SourceDialog::class.java.getDeclaredMethod("createCenterPanel").apply { isAccessible = true }.invoke(d) as javax.swing.JComponent
            com.intellij.util.ui.UIUtil.findComponentsOfType(center, javax.swing.JButton::class.java).single { it.text == "Test" }.doClick()
            val texts = com.intellij.util.ui.UIUtil.findComponentsOfType(center, javax.swing.JLabel::class.java).map { it.text.orEmpty() }
            assertTrue(texts.toString(), texts.any { it.contains("Not a valid URL") })
        } finally {
            com.intellij.openapi.util.Disposer.dispose(d.disposable)
        }
    }

    fun testBundleLayersAreJson() {
        // OCI bundle layers hold the resource as JSON, which the YAML loader reads as flow mappings.
        val f = myFixture.configureByText("b.yaml",
            """{"apiVersion":"tekton.dev/v1beta1","kind":"Task","metadata":{"name":"git-clone"},"spec":{"params":[{"name":"url"}],"steps":[{"name":"s","image":"alpine"}]}}""")
        val task = com.laamella.tekton.loader.PsiLoader.load(f as org.jetbrains.yaml.psi.YAMLFile).single().resource as com.laamella.tekton.model.Task
        assertEquals("git-clone", task.name)
        assertEquals(listOf("url"), task.params.map { it.name })
        assertEquals(1, task.steps.size)
    }

    fun testIgnoreAndNoSource() {
        ProjectSourcesSettings.getInstance(project).update(emptyList(), listOf("cluster/*", "task/legacy"))
        val sources = TektonSources.getInstance(project)
        val cluster = Ref.Resolver("cluster", listOf(com.laamella.tekton.model.ParamValue("name",
            com.laamella.tekton.model.Value.Str("x", SourceRef.NONE), SourceRef.NONE)), SourceRef.NONE)
        assertEquals(Unresolved.Ignored, sources.resolveRemote(cluster, false).why)
        assertEquals(Unresolved.Ignored, sources.resolveLocal(Ref.Local("legacy", null, SourceRef.NONE), false).why)
        val hub = Ref.Resolver("hub", emptyList(), SourceRef.NONE)
        assertEquals(Unresolved.NoSource, sources.resolveRemote(hub, false).why)
    }
}
