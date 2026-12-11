package com.laamella.tekton.sources

import com.laamella.tekton.model.ParamValue
import com.laamella.tekton.model.Ref
import com.laamella.tekton.model.SourceRef
import com.laamella.tekton.model.Value
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemotesTest {
    private fun ref(resolver: String, vararg params: Pair<String, String>) =
        Ref.Resolver(resolver, params.map { (k, v) -> ParamValue(k, Value.Str(v, SourceRef.NONE), SourceRef.NONE) }, SourceRef.NONE)

    @Test
    fun gitDefaultsAndUrlForms() {
        assertEquals(Remote.Git("https://github.com/tektoncd/catalog", null, "task/x/0.1/x.yaml", "Task"),
            Remotes.parse(ref("git", "pathInRepo" to "/task/x/0.1/x.yaml"), false))
        assertEquals("https://gitlab.com/o/r", (Remotes.parse(ref("git", "url" to "git@gitlab.com:o/r.git"), false) as Remote.Git).url)
        assertEquals("https://git.example/o/r", (Remotes.parse(ref("git", "serverURL" to "https://git.example/", "org" to "o", "repo" to "r"), false) as Remote.Git).url)
        assertEquals("Pipeline", Remotes.parse(ref("git", "url" to "https://x/y"), true).kind)
    }

    @Test
    fun httpRefsAndUrlSources() {
        val h = Remotes.parse(ref("http", "url" to "https://raw.example/org/tasks/build.yaml"), false)
        assertEquals(Remote.Http("https://raw.example/org/tasks/build.yaml", "Task"), h)
        assertTrue(Remotes.serves(Source(SourceType.URL, "https://raw.example/org/"), h))
        assertTrue(Remotes.serves(Source(SourceType.URL, "https://raw.example/org"), h))
        assertFalse(Remotes.serves(Source(SourceType.URL, "https://raw.example/or"), h))
        assertFalse(Remotes.serves(Source(SourceType.URL, "https://other.example/"), h))
        assertFalse(Remotes.serves(Source(SourceType.GIT, "https://raw.example/org"), h))
        assertEquals("http/https://raw.example/org/tasks/build.yaml", Remotes.ignoreKey(ref("http", "url" to "https://raw.example/org/tasks/build.yaml"), false))
        assertEquals("build.yaml", Remotes.fileName(h))
        assertTrue(Remotes.under("/a/b/", "/a/b/c.yaml"))
        assertFalse(Remotes.under("/a/b", "/a/bc.yaml"))
    }

    @Test
    fun rawUrls() {
        val g = Remote.Git("https://github.com/tektoncd/catalog", null, "task/a.yaml", "Task")
        assertEquals("https://raw.githubusercontent.com/tektoncd/catalog/main/task/a.yaml", Remotes.rawUrl(g, ""))
        assertEquals("https://raw.githubusercontent.com/tektoncd/catalog/v1/task/a.yaml", Remotes.rawUrl(g.copy(revision = "v1"), "main"))
        assertEquals("https://gitlab.com/o/r/-/raw/dev/a.yaml", Remotes.rawUrl(Remote.Git("https://gitlab.com/o/r", null, "a.yaml", "Task"), "dev"))
        assertEquals("https://codeberg.org/o/r/raw/main/a.yaml", Remotes.rawUrl(Remote.Git("https://codeberg.org/o/r", "main", "a.yaml", "Task"), ""))
    }

    @Test
    fun hubUrls() {
        val h = Remotes.parse(ref("hub", "name" to "git-clone", "version" to "0.9"), false) as Remote.Hub
        assertEquals("https://artifacthub.io/api/v1/packages/tekton-task/tekton-catalog-tasks/git-clone/0.9.0", Remotes.hubUrl(h, ""))
        val t = Remotes.parse(ref("hub", "type" to "tekton", "name" to "git-clone", "version" to "0.9.1"), false) as Remote.Hub
        assertEquals("https://hub.example/v1/resource/Tekton/task/git-clone/0.9/yaml", Remotes.hubUrl(t, "https://hub.example/"))
        assertTrue(h.immutable)
    }

    @Test
    fun servesMatchesByTypeAndPrefix() {
        val git = Remotes.parse(ref("git", "url" to "https://github.com/tektoncd/catalog.git"), false)
        assertTrue(Remotes.serves(Source(SourceType.GIT, "https://github.com/tektoncd"), git))
        assertTrue(Remotes.serves(Source(SourceType.GIT, "git@github.com:tektoncd/catalog"), git))
        assertFalse(Remotes.serves(Source(SourceType.GIT, "https://github.com/tekton"), git))
        val bundle = Remotes.parse(ref("bundles", "bundle" to "ghcr.io/tektoncd/catalog/upstream/tasks/git-clone:0.9", "name" to "git-clone"), false)
        assertTrue(Remotes.serves(Source(SourceType.OCI, "ghcr.io/tektoncd/catalog/"), bundle))
        assertFalse(Remotes.serves(Source(SourceType.OCI, "quay.io"), bundle))
        val hub = Remotes.parse(ref("hub", "name" to "x"), false)
        assertTrue(Remotes.serves(Source(SourceType.HUB, "https://artifacthub.io"), hub))
        assertFalse(Remotes.serves(Source(SourceType.HUB, "https://hub.example", "tekton"), hub))
        assertFalse(Remotes.serves(Source(SourceType.DIR, "/tmp"), hub))
    }

    @Test
    fun ignoreKeysAndPatterns() {
        assertEquals("task/build", Remotes.ignoreKey(Ref.Local("build", null, SourceRef.NONE), false))
        assertEquals("clustertask/build", Remotes.ignoreKey(Ref.Local("build", "ClusterTask", SourceRef.NONE), false))
        assertEquals("pipeline/p", Remotes.ignoreKey(Ref.Local("p", null, SourceRef.NONE), true))
        assertEquals("cluster/foo", Remotes.ignoreKey(ref("cluster", "name" to "foo"), false))
        assertEquals("git/task/a.yaml", Remotes.ignoreKey(ref("git", "pathInRepo" to "task/a.yaml"), false))
        assertTrue(Remotes.matches("cluster/*", "cluster/foo"))
        assertTrue(Remotes.matches("task/build", "task/build"))
        assertFalse(Remotes.matches("task/b", "task/build"))
        assertFalse(Remotes.matches("task.build", "taskxbuild"))
    }
}
