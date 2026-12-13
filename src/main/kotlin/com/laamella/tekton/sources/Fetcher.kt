package com.laamella.tekton.sources

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.GZIPInputStream

class HttpResponse(val code: Int, headers: Map<String, String>, val body: ByteArray) {
    val headers: Map<String, String> = headers.mapKeys { it.key.lowercase() }
    fun header(name: String): String? = headers[name.lowercase()]
    val text: String get() = String(body, Charsets.UTF_8)
}

/** One GET, without following redirects. Replaced by a fake in tests. */
fun interface Http {
    fun get(url: String, headers: Map<String, String>): HttpResponse

    companion object {
        private const val MAX = 16 shl 20

        /** Plain JDK HTTP; the IDE installs its proxy settings as the JVM's default ProxySelector. */
        val JDK = Http { url, headers ->
            val c = connection(url)
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "tekton-pipeline-viewer")
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            try {
                val code = c.responseCode
                val stream = if (code >= 400) c.errorStream else c.inputStream
                val body = stream?.use { s ->
                    val bytes = s.readNBytes(MAX + 1)
                    if (bytes.size > MAX) throw FetchException("Response from $url is larger than ${MAX shr 20} MB")
                    bytes
                } ?: ByteArray(0)
                HttpResponse(code, c.headerFields.filterKeys { it != null }.mapValues { it.value.firstOrNull() ?: "" }, body)
            } finally {
                c.disconnect()
            }
        }

        private fun connection(url: String): HttpURLConnection {
            val parsed = try {
                URI(url).toURL()
            } catch (e: URISyntaxException) {
                throw FetchException("Not a valid URL: $url")
            } catch (e: IllegalArgumentException) { // not absolute
                throw FetchException("Not a valid URL: $url")
            }
            return parsed.openConnection() as? HttpURLConnection ?: throw FetchException("Not an http(s) URL: $url")
        }
    }
}

/**
 * Fetches the YAML text a remote ref points at (design §6.1): git as raw files over HTTPS, hub
 * resources through the hub API, bundles from an OCI registry (anonymous, or with credentials
 * from the docker config file), http refs with a plain GET.
 */
class Fetcher(private val http: Http = Http.JDK, private val dockerConfig: Path? = defaultDockerConfig()) {

    fun fetch(r: Remote, source: Source): String = when (r) {
        is Remote.Git -> get(Remotes.rawUrl(r, source.option)).text
        is Remote.Hub -> hub(r, source)
        is Remote.Bundle -> bundle(r)
        is Remote.Http -> get(r.url).text
        is Remote.Other -> throw FetchException("The ${r.resolver} resolver has no task source type")
    }

    private fun hub(h: Remote.Hub, source: Source): String {
        val url = Remotes.hubUrl(h, source.location)
        val json = parseJson(get(url, mapOf("Accept" to "application/json")).text, url)
        val data = json.getAsJsonObject("data") ?: throw FetchException("No data in hub response from $url")
        val yaml = data.get(if (h.type == "tekton") "yaml" else "manifestRaw")
        if (yaml == null || yaml.isJsonNull) throw FetchException("No YAML in hub response from $url")
        return yaml.asString
    }

    // ------------------------------------------------------------------ OCI

    /** `[host/]repo[:tag][@digest]`, with Docker Hub defaults. */
    data class Image(val registry: String, val repository: String, val reference: String) {
        val base get() = (if (registry.startsWith("localhost") || registry.startsWith("127.0.0.1")) "http://" else "https://") + "$registry/v2/$repository"

        companion object {
            fun parse(image: String): Image {
                var rest = image.trim()
                var reference = "latest"
                rest.indexOf('@').takeIf { it >= 0 }?.let { reference = rest.substring(it + 1); rest = rest.substring(0, it) }
                val slash = rest.indexOf('/')
                val first = if (slash < 0) "" else rest.substring(0, slash)
                var registry = "docker.io"
                if (slash >= 0 && (first.contains('.') || first.contains(':') || first == "localhost")) {
                    registry = first; rest = rest.substring(slash + 1)
                }
                val colon = rest.lastIndexOf(':')
                if (colon >= 0) {
                    if (reference == "latest") reference = rest.substring(colon + 1)
                    rest = rest.substring(0, colon)
                }
                if (registry == "docker.io") {
                    registry = "registry-1.docker.io"
                    if (!rest.contains('/')) rest = "library/$rest"
                }
                return Image(registry, rest, reference)
            }
        }
    }

    private val manifestTypes = listOf(
        "application/vnd.oci.image.manifest.v1+json",
        "application/vnd.docker.distribution.manifest.v2+json",
        "application/vnd.oci.image.index.v1+json",
        "application/vnd.docker.distribution.manifest.list.v2+json",
    ).joinToString(", ")

    private fun bundle(b: Remote.Bundle): String {
        val image = Image.parse(b.image)
        val auth = Auth(image)
        var manifest = parseJson(auth.get("${image.base}/manifests/${image.reference}", mapOf("Accept" to manifestTypes)).text, b.image)
        manifest.getAsJsonArray("manifests")?.firstOrNull()?.asJsonObject?.get("digest")?.asString?.let { digest ->
            manifest = parseJson(auth.get("${image.base}/manifests/$digest", mapOf("Accept" to manifestTypes)).text, b.image)
        }
        val layers = manifest.getAsJsonArray("layers") ?: throw FetchException("${b.image} has no layers")
        val kind = b.kind.lowercase()
        val wanted = layers.map { it.asJsonObject }.firstOrNull { l ->
            val a = l.getAsJsonObject("annotations")
            a?.get("dev.tekton.image.kind")?.asString == kind && a.get("dev.tekton.image.name")?.asString == b.name
        } ?: throw FetchException("Bundle ${b.image} contains no $kind '${b.name}'")
        val blob = auth.get("${image.base}/blobs/${wanted.get("digest").asString}", emptyMap()).body
        return String(layerContent(blob), Charsets.UTF_8)
    }

    /** Bearer-token handshake (anonymous or docker config credentials) and redirects for one image. */
    private inner class Auth(val image: Image) {
        private var token: String? = null

        fun get(url: String, headers: Map<String, String>): HttpResponse {
            var r = send(url, headers)
            if (r.code == 401 && token == null) {
                token = token(r.header("WWW-Authenticate") ?: throw FetchException("${image.registry} requires authentication"))
                r = send(url, headers)
            }
            if (r.code != 200) throw FetchException(status(r, url))
            return r
        }

        private fun send(url: String, headers: Map<String, String>): HttpResponse {
            val h = headers + (token?.let { mapOf("Authorization" to it) } ?: emptyMap())
            val r = http.get(url, h)
            if (r.code in 300..399) {
                // Blobs redirect to storage hosts that reject the registry's token.
                val location = r.header("Location") ?: throw FetchException("Redirect without location from $url")
                return http.get(URI(url).resolve(location).toString(), headers)
            }
            return r
        }

        private fun token(challenge: String): String {
            val basic = credentials(image.registry)
            if (challenge.startsWith("Basic", ignoreCase = true))
                return basic?.let { "Basic $it" } ?: throw FetchException("${image.registry} requires a login (docker login)")
            val params = Regex("""(\w+)="([^"]*)"""").findAll(challenge).associate { it.groupValues[1] to it.groupValues[2] }
            val realm = params["realm"] ?: throw FetchException("Unsupported authentication challenge from ${image.registry}")
            val scope = params["scope"] ?: image.repository.takeIf { it.isNotEmpty() }?.let { "repository:$it:pull" }
            val query = listOfNotNull(params["service"]?.let { "service=" + enc(it) }, scope?.let { "scope=" + enc(it) })
            val r = http.get(realm + (if ('?' in realm) "&" else "?") + query.joinToString("&"),
                basic?.let { mapOf("Authorization" to "Basic $it") } ?: emptyMap())
            if (r.code != 200) throw FetchException(status(r, realm))
            val json = parseJson(r.text, realm)
            val t = (json.get("token") ?: json.get("access_token"))?.asString ?: throw FetchException("No token from $realm")
            return "Bearer $t"
        }
    }

    /**
     * Checks that [source] can be reached, without fetching any ref (design §9, Test button).
     * Returns a one-line result; throws [FetchException] or an IOException when it cannot.
     */
    fun probe(source: Source): String {
        val loc = source.location.trim()
        return when (source.type) {
            SourceType.DIR -> {
                val root = Path.of(loc)
                if (!Files.isDirectory(root)) throw FetchException("Not a directory: $loc")
                val n = DirScanner.scan(root).values.sumOf { it.size }
                "Found $n Tekton resource" + (if (n == 1) "" else "s") + " in $loc"
            }
            SourceType.GIT -> {
                val url = Remotes.normalizeGitUrl(loc)
                get(url)
                "Repository $url is reachable (paths are only checked when a ref uses them)"
            }
            SourceType.HUB -> {
                val base = loc.trimEnd('/').ifEmpty { "https://artifacthub.io" }
                val url = if (Remotes.hubType(source) == "tekton") "$base/v1/catalogs" else "$base/api/v1/packages/search?kind=7&limit=1"
                get(url, mapOf("Accept" to "application/json"))
                "Hub API at $base answers"
            }
            SourceType.OCI -> {
                // The API root needs no repository scope; a prefix is usually not a repository anyway.
                val first = loc.substringBefore('/')
                val hosted = first.contains('.') || first.contains(':') || first == "localhost"
                val host = (if (hosted) first else "docker.io").let { if (it == "docker.io") "registry-1.docker.io" else it }
                val i = Image(host, "", "")
                val root = i.base.substringBefore("/v2/") + "/v2/"
                val r = http.get(root, emptyMap())
                val challenge = r.header("WWW-Authenticate") ?: ""
                val shown = if (hosted) host else "docker.io"
                when {
                    r.code == 200 -> "Registry $shown answers"
                    r.code != 401 -> throw FetchException(status(r, root))
                    credentials(host) != null -> { Auth(i).get(root, emptyMap()); "Registry $shown answers; logged in with your docker config" }
                    challenge.startsWith("Basic", ignoreCase = true) -> throw FetchException("$shown requires a login (docker login)")
                    // Anonymous tokens are only handed out per repository: checked when a ref uses one.
                    else -> "Registry $shown answers (anonymous; repositories are checked when a ref uses them)"
                }
            }
            SourceType.URL -> {
                if (!loc.startsWith("http://") && !loc.startsWith("https://")) throw FetchException("Not an http(s) URL: $loc")
                val r = http.get(loc, emptyMap())
                "Host ${URI(loc).host} answers (HTTP ${r.code} for the prefix itself; files below it are checked when a ref uses them)"
            }
        }
    }

    /** Base64 `user:password` for [registry] from the docker config file (`auths` only, no credential helpers). */
    fun credentials(registry: String): String? {
        val file = dockerConfig?.takeIf { Files.isRegularFile(it) } ?: return null
        val auths = runCatching { JsonParser.parseString(Files.readString(file)).asJsonObject.getAsJsonObject("auths") }.getOrNull() ?: return null
        val keys = if (registry == "registry-1.docker.io") listOf("https://index.docker.io/v1/", "docker.io", "index.docker.io") else listOf(registry, "https://$registry")
        return keys.firstNotNullOfOrNull { auths.getAsJsonObject(it)?.get("auth")?.asString }
    }

    private fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResponse {
        var u = url
        repeat(5) {
            val r = http.get(u, headers)
            if (r.code in 300..399) { u = URI(u).resolve(r.header("Location") ?: return r).toString(); return@repeat }
            if (r.code != 200) throw FetchException(status(r, u))
            return r
        }
        throw FetchException("Too many redirects from $url")
    }

    companion object {
        fun defaultDockerConfig(): Path? =
            (System.getenv("DOCKER_CONFIG")?.let { Path.of(it) } ?: System.getProperty("user.home")?.let { Path.of(it, ".docker") })?.resolve("config.json")

        private fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8)

        private fun status(r: HttpResponse, url: String) = when (r.code) {
            404 -> "Not found: $url"
            401, 403 -> "Access denied (${r.code}): $url"
            else -> "HTTP ${r.code} from $url"
        }

        private fun parseJson(text: String, what: String): JsonObject =
            runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: throw FetchException("Not JSON: $what")

        /** A bundle layer: possibly gzipped, then a tar holding one file, or the raw resource. */
        fun layerContent(blob: ByteArray): ByteArray {
            var data = blob
            if (data.size > 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte())
                data = GZIPInputStream(ByteArrayInputStream(data)).use { it.readNBytes(16 shl 20) }
            // A tar header has "ustar" at offset 257.
            if (data.size >= 512 && String(data, 257, 5, Charsets.US_ASCII) == "ustar") {
                val sizeField = String(data, 124, 12, Charsets.US_ASCII).trim { it <= ' ' || it == '\u0000' }
                val size = sizeField.toLong(8).toInt()
                return data.copyOfRange(512, 512 + size)
            }
            return data
        }
    }
}
