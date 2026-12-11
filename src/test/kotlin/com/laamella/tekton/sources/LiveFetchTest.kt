package com.laamella.tekton.sources

import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertTrue

/** Fetches from the real hosts. Opt in with TEKTON_LIVE=1; skipped otherwise. */
class LiveFetchTest {
    private val f = Fetcher()

    private fun live() = assumeTrue(System.getenv("TEKTON_LIVE") == "1")

    private fun assertTask(yaml: String, name: String) =
        assertTrue(Regex(""""?kind"?:\s*"?Task""").containsMatchIn(yaml) && yaml.contains(name), yaml.take(300))

    @Test
    fun git() {
        live()
        assertTask(f.fetch(Remote.Git("https://github.com/tektoncd/catalog", "main", "task/git-clone/0.9/git-clone.yaml", "Task"),
            Source(SourceType.GIT, "https://github.com/tektoncd")), "git-clone")
    }

    @Test
    fun probes() {
        live()
        println(f.probe(Source(SourceType.GIT, "https://github.com/tektoncd/catalog")))
        println(f.probe(Source(SourceType.HUB, "")))
        println(f.probe(Source(SourceType.OCI, "ghcr.io/tektoncd/catalog")))
        println(f.probe(Source(SourceType.OCI, "docker.io/library")))
        println(f.probe(Source(SourceType.URL, "https://raw.githubusercontent.com/tektoncd/catalog/")))
        f.fetch(Remote.Http("https://raw.githubusercontent.com/tektoncd/catalog/main/task/git-clone/0.9/git-clone.yaml", "Task"),
            Source(SourceType.URL, "https://raw.githubusercontent.com/tektoncd/")).let { assertTask(it, "git-clone") }
    }

    @Test
    fun artifactHub() {
        live()
        assertTask(f.fetch(Remote.Hub("artifact", null, "git-clone", "0.9", "Task"), Source(SourceType.HUB, "")), "git-clone")
    }

    @Test
    fun bundle() {
        live()
        assertTask(f.fetch(Remote.Bundle("ghcr.io/tektoncd/catalog/upstream/tasks/git-clone:0.9", "git-clone", "Task"),
            Source(SourceType.OCI, "ghcr.io/tektoncd")), "git-clone")
    }
}
