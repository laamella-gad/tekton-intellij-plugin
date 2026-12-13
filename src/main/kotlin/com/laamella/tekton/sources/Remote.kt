package com.laamella.tekton.sources

import com.laamella.tekton.model.Ref

/** Kinds of task source (design §6.1). [option] is what the source's third field means. */
enum class SourceType(val label: String, val locationHint: String, val option: String?) {
    DIR("Local directory", "/path/to/catalog", null),
    GIT("Git repository", "https://github.com/tektoncd/catalog", "Default revision"),
    HUB("Hub", "https://artifacthub.io", "Hub type (artifact or tekton)"),
    OCI("OCI registry", "ghcr.io/tektoncd/catalog", null),
    URL("URL prefix", "https://raw.githubusercontent.com/myorg/tasks/", null),
}

/**
 * A configured place where Tasks and Pipelines live. [location] is a directory, a repository URL
 * (or URL prefix), a hub endpoint, a registry host with an optional repository prefix, or the
 * start of the URLs `resolver: http` refs may fetch.
 */
data class Source(val type: SourceType, val location: String, val option: String = "") {
    override fun toString() = "${type.label} $location" + if (option.isEmpty()) "" else " ($option)"
}

/**
 * What a `resolver:` ref asks for, in a form the fetchers understand. [kind] is the Tekton kind
 * of the wanted resource (`Task`, `Pipeline`, `StepAction`), [name] its name when the ref says it.
 */
sealed interface Remote {
    val kind: String
    val name: String?

    /** True when the target can never change (commit SHA, digest, fixed hub version): cached forever. */
    val immutable: Boolean

    /** Identifies the fetched content in the cache. */
    val cacheKey: String

    /** `resolver: git` with a `url` (or the `org`/`repo` SCM form, taken as GitHub-like). */
    data class Git(val url: String, val revision: String?, val path: String, override val kind: String) : Remote {
        override val name: String? get() = null
        override val immutable get() = revision != null && SHA.matches(revision)
        override val cacheKey get() = "git|$url|${revision ?: ""}|$path"
    }

    /** `resolver: hub`; [type] is `artifact` (Artifact Hub, the default) or `tekton`. */
    data class Hub(val type: String, val catalog: String?, override val name: String, val version: String?, override val kind: String) : Remote {
        override val immutable get() = version != null && VERSION.matches(version)
        override val cacheKey get() = "hub|$type|${catalog ?: ""}|$name|${version ?: ""}|$kind"
    }

    /** `resolver: bundles` (and the v1beta1 `bundle:` field): one layer of an OCI image. */
    data class Bundle(val image: String, override val name: String, override val kind: String) : Remote {
        override val immutable get() = image.contains("@sha256:")
        override val cacheKey get() = "oci|$image|$name|$kind"
    }

    /** `resolver: http`: the file at [url]. Only fetched when a URL prefix source allows the host. */
    data class Http(val url: String, override val kind: String) : Remote {
        override val name: String? get() = null
        override val immutable get() = false
        override val cacheKey get() = "http|$url|$kind"
    }

    /** `resolver: cluster` and others: nothing to fetch; only a same-named resource in a directory source applies. */
    data class Other(val resolver: String, override val name: String?, override val kind: String) : Remote {
        override val immutable get() = false
        override val cacheKey get() = "other|$resolver|${name ?: ""}|$kind"
    }

    companion object {
        private val SHA = Regex("[0-9a-f]{40}")
        private val VERSION = Regex("""\d+\.\d+(\.\d+)?""")
    }
}

object Remotes {
    /** Tekton-style lowercase kind (`task`, `pipeline`, `stepaction`) to the resource kind. */
    fun kindOf(param: String?, wantPipeline: Boolean): String = when (param?.lowercase()) {
        "pipeline" -> "Pipeline"
        "stepaction" -> "StepAction"
        "task" -> "Task"
        else -> if (wantPipeline) "Pipeline" else "Task"
    }

    /**
     * What [ref] asks for, with the defaults the Tekton resolvers apply (git: the catalog repo at
     * `main`; hub: Artifact Hub's `tekton-catalog-tasks`/`-pipelines`).
     */
    fun parse(ref: Ref.Resolver, wantPipeline: Boolean): Remote {
        val p = ref.params.associate { it.name to it.value.display() }
        val kind = kindOf(p["kind"], wantPipeline)
        return when (ref.resolver) {
            "git" -> {
                val url = p["url"] ?: p["repo"]?.let { repo ->
                    val server = p["serverURL"]?.trimEnd('/') ?: "https://github.com"
                    p["org"]?.let { "$server/$it/$repo" } ?: "$server/$repo"
                } ?: "https://github.com/tektoncd/catalog"
                Remote.Git(normalizeGitUrl(url), p["revision"], p["pathInRepo"]?.trimStart('/') ?: "", kind)
            }
            "hub" -> Remote.Hub(p["type"] ?: "artifact", p["catalog"], p["name"] ?: "", p["version"], kind)
            "bundles" -> Remote.Bundle(p["bundle"] ?: "", p["name"] ?: "", kind)
            "http" -> Remote.Http(p["url"] ?: "", kind)
            else -> Remote.Other(ref.resolver, p["name"], kind)
        }
    }

    /** `git@host:o/r.git`, `https://host/o/r.git/` → `https://host/o/r`. */
    fun normalizeGitUrl(url: String): String {
        var u = url.trim()
        Regex("""^git@([^:]+):(.*)$""").matchEntire(u)?.let { u = "https://${it.groupValues[1]}/${it.groupValues[2]}" }
        u = u.removePrefix("ssh://git@").let { if (it != u) "https://$it" else u }
        return u.trimEnd('/').removeSuffix(".git")
    }

    /** True if [source] is the kind of source that can serve [r] and its location matches. */
    fun serves(source: Source, r: Remote): Boolean = when (source.type) {
        SourceType.DIR -> false // directories serve by name, see TektonSources
        SourceType.GIT -> r is Remote.Git && urlMatch(normalizeGitUrl(source.location), r.url)
        SourceType.HUB -> r is Remote.Hub && hubType(source) == r.type
        SourceType.OCI -> r is Remote.Bundle && imageMatch(source.location.trim().trimEnd('/'), r.image)
        SourceType.URL -> r is Remote.Http && urlMatch(source.location.trim().trimEnd('/'), r.url)
    }

    /** The file name a git or http ref points at. */
    fun fileName(r: Remote): String? = when (r) {
        is Remote.Git -> r.path.substringAfterLast('/')
        is Remote.Http -> r.url.substringBefore('?').substringAfterLast('/')
        else -> null
    }.takeIf { !it.isNullOrEmpty() }

    /** True if [path] is [dir] or inside it. */
    fun under(dir: String, path: String): Boolean {
        val d = dir.trim().trimEnd('/')
        return d.isNotEmpty() && (path == d || path.startsWith("$d/"))
    }

    fun hubType(source: Source): String = source.option.trim().lowercase().ifEmpty { "artifact" }

    /** Scheme, authority (host and port) and the rest. Not `java.net.URI`: a ref may hold placeholders, which it rejects. */
    private val HTTP_URL = Regex("""(https?)://([^/?#\\]+)(.*)""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /**
     * True if [url] is [prefix] or below it on the same server. The servers are compared as a whole, and a user
     * name is refused: `https://github.com@evil.example/` is a request to `evil.example`.
     */
    private fun urlMatch(prefix: String, url: String): Boolean {
        val (scheme, server, path) = HTTP_URL.matchEntire(url)?.destructured ?: return false
        val (wantedScheme, wantedServer, wantedPath) = HTTP_URL.matchEntire(prefix)?.destructured ?: return false
        return '@' !in server && scheme.equals(wantedScheme, true) && server.equals(wantedServer, true) &&
            (path == wantedPath || path.startsWith("$wantedPath/"))
    }

    /** True if [image] is [prefix], below it, or a tag (`:`) or digest (`@`) of it. Before a `/`, a `:` would be a port. */
    private fun imageMatch(prefix: String, image: String): Boolean {
        if (prefix.isEmpty() || !image.startsWith(prefix)) return false
        val rest = image.substring(prefix.length)
        return rest.isEmpty() || rest[0] == '/' || rest[0] in ":@" && '/' !in rest
    }

    /** The string an ignore pattern is matched against: `task/x`, `hub/git-clone`, `git/path/in/repo.yaml`, … */
    fun ignoreKey(ref: Ref, wantPipeline: Boolean): String = when (ref) {
        is Ref.Local -> (if (wantPipeline) "pipeline" else (ref.kind ?: "Task").lowercase()) + "/" + ref.name
        is Ref.Resolver -> ref.resolver + "/" + when (val r = parse(ref, wantPipeline)) {
            is Remote.Git -> r.path
            is Remote.Hub -> r.name
            is Remote.Bundle -> r.name
            is Remote.Http -> r.url
            is Remote.Other -> r.name ?: ""
        }
    }

    /** Glob match where `*` stands for any text. */
    fun matches(pattern: String, key: String): Boolean =
        Regex(pattern.trim().split('*').joinToString(".*") { Regex.escape(it) }).matches(key)

    /** Raw-file URL for a git ref on a well-known forge: GitHub, GitLab, or Gitea/Forgejo/Bitbucket style. */
    fun rawUrl(g: Remote.Git, defaultRevision: String): String {
        val rev = g.revision ?: defaultRevision.ifEmpty { "main" }
        val m = Regex("""^https?://([^/]+)/(.+)$""").matchEntire(g.url) ?: throw FetchException("Not an http(s) git URL: ${g.url}")
        val (host, repo) = m.destructured
        return when {
            host == "github.com" -> "https://raw.githubusercontent.com/$repo/$rev/${g.path}"
            host.contains("gitlab") -> "${g.url}/-/raw/$rev/${g.path}"
            else -> "${g.url}/raw/$rev/${g.path}"
        }
    }

    /** API URL of a hub resource, as the Tekton hub resolver builds it. */
    fun hubUrl(h: Remote.Hub, endpoint: String): String {
        val base = endpoint.trim().trimEnd('/').ifEmpty { "https://artifacthub.io" }
        val kind = h.kind.lowercase()
        return if (h.type == "tekton") {
            val ver = h.version?.split('.')?.take(2)?.joinToString(".")
            "$base/v1/resource/${h.catalog ?: "Tekton"}/$kind/${h.name}" + (ver?.let { "/$it/yaml" } ?: "/yaml")
        } else {
            val ver = h.version?.let { if (it.split('.').size == 2) "$it.0" else it }
            val catalog = h.catalog ?: if (kind == "pipeline") "tekton-catalog-pipelines" else "tekton-catalog-tasks"
            "$base/api/v1/packages/tekton-$kind/$catalog/${h.name}" + (ver?.let { "/$it" } ?: "")
        }
    }
}

class FetchException(message: String) : Exception(message)
