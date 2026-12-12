package com.laamella.tekton.ide.sources

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.model.ParamValue
import com.laamella.tekton.model.Ref
import com.laamella.tekton.model.SourceRef
import com.laamella.tekton.model.Value
import com.laamella.tekton.sources.Source
import com.laamella.tekton.sources.SourceType
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** Reported: after adding a source there was no word on fetching, success, or the ref it was added for. */
class SourceFeedbackTest : BasePlatformTestCase() {
    private val shown = CopyOnWriteArrayList<Notification>()
    private var server: HttpServer? = null

    override fun setUp() {
        super.setUp()
        project.messageBus.connect(testRootDisposable)
            .subscribe(Notifications.TOPIC, object : Notifications { override fun notify(n: Notification) { shown += n } })
    }

    override fun tearDown() {
        try {
            server?.stop(0)
            ProjectSourcesSettings.getInstance(project).update(emptyList(), emptyList())
        } finally {
            super.tearDown()
        }
    }

    private fun titled(prefix: String) = shown.firstOrNull { it.title.startsWith(prefix) }

    private fun waitFor(prefix: String): Notification {
        val end = System.currentTimeMillis() + 10_000
        while (true) {
            titled(prefix)?.let { return it }
            check(System.currentTimeMillis() < end) { "Timed out waiting for '$prefix'; shown: ${shown.map { it.title }}" }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    private fun httpRef(url: String) =
        Ref.Resolver("http", listOf(ParamValue("url", Value.Str(url, SourceRef.NONE), SourceRef.NONE)), SourceRef.NONE)

    private fun serve(): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            val body = if (ex.requestURI.path == "/clone.yaml") "apiVersion: tekton.dev/v1\nkind: Task\nmetadata:\n  name: clone\nspec:\n  steps: []\n" else null
            ex.sendResponseHeaders(if (body != null) 200 else 404, body?.toByteArray()?.size?.toLong() ?: -1)
            body?.let { ex.responseBody.use { o -> o.write(it.toByteArray()) } }
            ex.close()
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/"
    }

    private fun addAndFollow(source: Source, ref: Ref) {
        TektonSources.getInstance(project)  // exists before the source is added, as in the IDE
        ProjectSourcesSettings.getInstance(project).update(listOf(source), emptyList())
        SourceFeedback.getInstance(project).follow(ref, false, null)
        TektonSources.getInstance(project).refresh()
    }

    fun testFetchedRefIsReported() {
        val base = serve()
        addAndFollow(Source(SourceType.URL, base), httpRef(base + "clone.yaml"))
        assertTrue(waitFor("Resolved http: clone.yaml").content.contains("Task clone"))
        assertNotNull(titled("Fetching Tekton refs"))
        assertTrue(waitFor("Fetched 1 Tekton ref").content.contains("clone.yaml from $base"))
        assertTrue(titled("Fetching Tekton refs")!!.isExpired)
    }

    fun testFailedFetchIsReported() {
        val base = serve()
        addAndFollow(Source(SourceType.URL, base), httpRef(base + "missing.yaml"))
        val n = waitFor("Still cannot resolve http: missing.yaml"); assertTrue(n.content, n.content.contains("Not found: ${base}missing.yaml"))
        assertTrue(waitFor("Could not fetch 1 of 1 Tekton ref").content.contains("missing.yaml"))
    }

    fun testSourceThatDoesNotServeTheRefIsReported() {
        addAndFollow(Source(SourceType.URL, "https://example.invalid/other/"), httpRef("https://example.invalid/tasks/clone.yaml"))
        assertTrue(waitFor("Still cannot resolve").content.contains("No task source serves this ref"))
        assertNull(titled("Fetching"))
    }

    fun testDirectoryScanIsReported() {
        val root = Files.createTempDirectory("tasks")
        Files.writeString(root.resolve("clone.yaml"), "apiVersion: tekton.dev/v1\nkind: Task\nmetadata:\n  name: clone\nspec:\n  steps: []\n")
        addAndFollow(Source(SourceType.DIR, root.toString()), Ref.Local("clone", null, SourceRef.NONE))
        assertTrue(waitFor("Resolved clone").content.contains("Task clone"))
        assertNotNull(titled("Scanning Tekton task source"))
        assertTrue(waitFor("Scanned Tekton task source").content.contains("1 Tekton resource"))

        // Requested: rescanning a known directory (Refresh, settings change) reports only failures.
        shown.clear()
        SourceFeedback.getInstance(project).follow(Ref.Local("clone", null, SourceRef.NONE), false, null)
        TektonSources.getInstance(project).refresh()
        waitFor("Resolved clone")
        assertEquals(listOf("Resolved clone"), shown.map { it.title })
    }
}
