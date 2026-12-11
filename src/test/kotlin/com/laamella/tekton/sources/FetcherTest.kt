package com.laamella.tekton.sources

import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FetcherTest {
    private class FakeHttp(val routes: Map<String, (Map<String, String>) -> HttpResponse>) : Http {
        val calls = ArrayList<Pair<String, Map<String, String>>>()
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            calls += url to headers
            return routes[url]?.invoke(headers) ?: HttpResponse(404, emptyMap(), ByteArray(0))
        }
    }

    private fun ok(body: String) = HttpResponse(200, emptyMap(), body.toByteArray())
    private fun ok(body: ByteArray) = HttpResponse(200, emptyMap(), body)

    private val yaml = "apiVersion: tekton.dev/v1\nkind: Task\nmetadata:\n  name: git-clone\n"

    @Test
    fun httpRef() {
        val f = Fetcher(FakeHttp(mapOf("https://raw.example/t.yaml" to { _ -> ok(yaml) })), null)
        assertEquals(yaml, f.fetch(Remote.Http("https://raw.example/t.yaml", "Task"), Source(SourceType.URL, "https://raw.example/")))
    }

    @Test
    fun probes() {
        val http = FakeHttp(mapOf(
            "https://github.com/o/r" to { _ -> ok("<html>") },
            "https://artifacthub.io/api/v1/packages/search?kind=7&limit=1" to { _ -> ok("{}") },
            "https://hub.example/v1/catalogs" to { _ -> ok("{}") },
            "https://ghcr.io/v2/" to { h -> if (h["Authorization"] == "Bearer t") ok("{}") else
                HttpResponse(401, mapOf("WWW-Authenticate" to "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\""), ByteArray(0)) },
            "https://ghcr.io/token?service=ghcr.io" to { _ -> ok("""{"token":"t"}""") },
            "https://raw.example/org/" to { _ -> HttpResponse(400, emptyMap(), ByteArray(0)) },
        ))
        val f = Fetcher(http, null)
        assertEquals("Repository https://github.com/o/r is reachable (paths are only checked when a ref uses them)",
            f.probe(Source(SourceType.GIT, "git@github.com:o/r.git")))
        assertEquals("Hub API at https://artifacthub.io answers", f.probe(Source(SourceType.HUB, "")))
        assertEquals("Hub API at https://hub.example answers", f.probe(Source(SourceType.HUB, "https://hub.example/", "tekton")))
        assertEquals("Registry ghcr.io answers (anonymous; repositories are checked when a ref uses them)", f.probe(Source(SourceType.OCI, "ghcr.io/tektoncd/catalog")))
        val config = Files.createTempFile("docker", ".json")
        Files.writeString(config, """{"auths":{"ghcr.io":{"auth":"dTpw"}}}""")
        assertEquals("Registry ghcr.io answers; logged in with your docker config", Fetcher(http, config).probe(Source(SourceType.OCI, "ghcr.io/x")))
        assertEquals("Basic dTpw", http.calls.last { it.first.contains("/token") }.second["Authorization"])
        assertEquals("Host raw.example answers (HTTP 400 for the prefix itself; files below it are checked when a ref uses them)",
            f.probe(Source(SourceType.URL, "https://raw.example/org/")))
        assertEquals("Not found: https://github.com/o/missing", assertFailsWith<FetchException> { f.probe(Source(SourceType.GIT, "https://github.com/o/missing")) }.message)
        assertFailsWith<FetchException> { f.probe(Source(SourceType.URL, "raw.example/org")) }

        val dir = Files.createTempDirectory("probe")
        Files.writeString(dir.resolve("t.yaml"), yaml)
        assertEquals("Found 1 Tekton resource in $dir", f.probe(Source(SourceType.DIR, dir.toString())))
        assertFailsWith<FetchException> { f.probe(Source(SourceType.DIR, dir.resolve("nope").toString())) }
    }

    @Test
    fun hubArtifactAndTekton() {
        val http = FakeHttp(mapOf(
            "https://artifacthub.io/api/v1/packages/tekton-task/tekton-catalog-tasks/git-clone/0.9.0" to { _ -> ok("""{"data":{"manifestRaw":${com.google.gson.Gson().toJson(yaml)}}}""") },
            "https://hub.example/v1/resource/Tekton/task/git-clone/0.9/yaml" to { _ -> ok("""{"data":{"yaml":"x: 1"}}""") },
        ))
        val f = Fetcher(http, null)
        assertEquals(yaml, f.fetch(Remote.Hub("artifact", null, "git-clone", "0.9", "Task"), Source(SourceType.HUB, "")))
        assertEquals("x: 1", f.fetch(Remote.Hub("tekton", null, "git-clone", "0.9", "Task"), Source(SourceType.HUB, "https://hub.example", "tekton")))
        val e = assertFailsWith<FetchException> { f.fetch(Remote.Hub("artifact", null, "nope", null, "Task"), Source(SourceType.HUB, "")) }
        assertEquals("Not found: https://artifacthub.io/api/v1/packages/tekton-task/tekton-catalog-tasks/nope", e.message)
    }

    @Test
    fun gitFollowsRedirect() {
        val http = FakeHttp(mapOf(
            "https://codeberg.org/o/r/raw/main/a.yaml" to { _ -> HttpResponse(302, mapOf("location" to "/o/r/raw/branch/main/a.yaml"), ByteArray(0)) },
            "https://codeberg.org/o/r/raw/branch/main/a.yaml" to { _ -> ok(yaml) },
        ))
        assertEquals(yaml, Fetcher(http, null).fetch(Remote.Git("https://codeberg.org/o/r", null, "a.yaml", "Task"), Source(SourceType.GIT, "https://codeberg.org")))
    }

    private fun tar(name: String, content: ByteArray): ByteArray {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header)
        String.format("%011o\u0000", content.size).toByteArray().copyInto(header, 124)
        "ustar\u000000".toByteArray().copyInto(header, 257)
        val padded = ByteArray((content.size + 511) / 512 * 512)
        content.copyInto(padded)
        return header + padded + ByteArray(1024)
    }

    private fun gzip(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    @Test
    fun layerContentFormats() {
        val y = yaml.toByteArray()
        assertEquals(yaml, String(Fetcher.layerContent(y)))
        assertEquals(yaml, String(Fetcher.layerContent(tar("task", y))))
        assertEquals(yaml, String(Fetcher.layerContent(gzip(tar("task", y)))))
    }

    @Test
    fun imageParsing() {
        assertEquals(Fetcher.Image("ghcr.io", "tektoncd/catalog/git-clone", "0.9"), Fetcher.Image.parse("ghcr.io/tektoncd/catalog/git-clone:0.9"))
        assertEquals(Fetcher.Image("registry-1.docker.io", "library/alpine", "latest"), Fetcher.Image.parse("alpine"))
        assertEquals(Fetcher.Image("localhost:5000", "t", "sha256:ab"), Fetcher.Image.parse("localhost:5000/t:1@sha256:ab"))
        assertEquals("http://localhost:5000/v2/t", Fetcher.Image.parse("localhost:5000/t").base)
    }

    @Test
    fun bundleWithTokenChallengeAndRedirect() {
        val base = "https://ghcr.io/v2/tektoncd/catalog/git-clone"
        val layer = gzip(tar("git-clone", yaml.toByteArray()))
        val authed = { h: Map<String, String> -> h["Authorization"] == "Bearer T" }
        val challenge = HttpResponse(401, mapOf("www-authenticate" to """Bearer realm="https://ghcr.io/token",service="ghcr.io",scope="repository:tektoncd/catalog/git-clone:pull""""), ByteArray(0))
        val http = FakeHttp(mapOf(
            "$base/manifests/0.9" to { h -> if (authed(h)) ok("""{"manifests":[{"digest":"sha256:m"}]}""") else challenge },
            "https://ghcr.io/token?service=ghcr.io&scope=repository%3Atektoncd%2Fcatalog%2Fgit-clone%3Apull" to { _ -> ok("""{"token":"T"}""") },
            "$base/manifests/sha256:m" to { h -> if (authed(h)) ok("""{"layers":[
                {"digest":"sha256:other","annotations":{"dev.tekton.image.kind":"pipeline","dev.tekton.image.name":"git-clone"}},
                {"digest":"sha256:l","annotations":{"dev.tekton.image.kind":"task","dev.tekton.image.name":"git-clone"}}]}""") else challenge },
            "$base/blobs/sha256:l" to { h -> if (authed(h)) HttpResponse(307, mapOf("location" to "https://storage.example/blob?sig=1"), ByteArray(0)) else challenge },
            "https://storage.example/blob?sig=1" to { h -> if (h.containsKey("Authorization")) HttpResponse(400, emptyMap(), ByteArray(0)) else ok(layer) },
        ))
        val f = Fetcher(http, null)
        assertEquals(yaml, f.fetch(Remote.Bundle("ghcr.io/tektoncd/catalog/git-clone:0.9", "git-clone", "Task"), Source(SourceType.OCI, "ghcr.io")))
        val e = assertFailsWith<FetchException> { f.fetch(Remote.Bundle("ghcr.io/tektoncd/catalog/git-clone:0.9", "nope", "Task"), Source(SourceType.OCI, "ghcr.io")) }
        assertEquals("Bundle ghcr.io/tektoncd/catalog/git-clone:0.9 contains no task 'nope'", e.message)
    }

    @Test
    fun dockerConfigCredentials() {
        val dir = Files.createTempDirectory("dockercfg")
        val cfg = dir.resolve("config.json")
        Files.writeString(cfg, """{"auths":{"https://index.docker.io/v1/":{"auth":"aHViOnB3"},"quay.io":{"auth":"cTpw"}}}""")
        val f = Fetcher(FakeHttp(emptyMap()), cfg)
        assertEquals("aHViOnB3", f.credentials("registry-1.docker.io"))
        assertEquals("cTpw", f.credentials("quay.io"))
        assertNull(f.credentials("ghcr.io"))
    }
}
