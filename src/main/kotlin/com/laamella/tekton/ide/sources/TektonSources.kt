package com.laamella.tekton.ide.sources

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.util.messages.Topic
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.*
import com.laamella.tekton.sources.*
import org.jetbrains.yaml.psi.YAMLFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Published on the project bus when fetched or scanned content changed what refs resolve to. */
fun interface TektonSourcesListener {
    fun sourcesChanged()

    companion object {
        @Topic.ProjectLevel
        val TOPIC = Topic(TektonSourcesListener::class.java, Topic.BroadcastDirection.NONE)
    }
}

/**
 * Resolves refs against the configured task sources (design §6.1, §6.2 steps 4 and 5): project
 * sources, then global ones, first match wins. Reads only what is on disk or cached; anything
 * missing is fetched or scanned in the background, and the ref reports [Unresolved.Pending] until
 * then. Never contacts a host that is not a registered source.
 */
@Service(Service.Level.PROJECT)
class TektonSources(private val project: Project) : Disposable {
    /** Changes whenever resolution results may differ; cached lint results depend on it. */
    val tracker = SimpleModificationTracker()

    private val dirIndexes = ConcurrentHashMap<String, Map<String, List<Path>>>()
    private val scanning = ConcurrentHashMap.newKeySet<String>()
    /**
     * Directories whose scan is a rescan: configured when the project opened, or scanned before in this
     * session. Only a failed rescan is reported; a new directory also gets its start and result.
     */
    private val knownRoots = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(sources().filter { it.type == SourceType.DIR }.map { it.location.trim() })
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Pair<Remote, Source>>()
    private val failures = ConcurrentHashMap<String, String>()
    /** Mutable cache entries checked against their source in this session. */
    private val refreshed = ConcurrentHashMap.newKeySet<String>()

    fun sources(): List<Source> = ProjectSourcesSettings.getInstance(project).sources + GlobalSourcesSettings.getInstance().sources
    private fun ignores(): List<String> = ProjectSourcesSettings.getInstance(project).ignores + GlobalSourcesSettings.getInstance().ignores
    private val offline get() = GlobalSourcesSettings.getInstance().offline

    fun isIgnored(ref: Ref, wantPipeline: Boolean): Boolean {
        val key = Remotes.ignoreKey(ref, wantPipeline)
        return ignores().any { Remotes.matches(it, key) }
    }

    /** Result of a lookup: the resource, or why there is none. */
    data class Lookup(val resource: TektonResource?, val why: Unresolved?)

    /** A by-name ref not found in the project: the directory sources. Read action required. */
    fun resolveLocal(ref: Ref.Local, wantPipeline: Boolean): Lookup {
        val kind = if (wantPipeline) "Pipeline" else ref.kind ?: "Task"
        var pending = false
        for (s in sources().filter { it.type == SourceType.DIR }) {
            when (val l = fromDir(s, kind, ref.name, ref.version)) {
                null -> pending = true
                else -> l.resource?.let { return l }
            }
        }
        return Lookup(null, when {
            isIgnored(ref, wantPipeline) -> Unresolved.Ignored
            pending -> Unresolved.Pending
            else -> null
        })
    }

    /** A `resolver:` ref. Read action required. */
    fun resolveRemote(ref: Ref.Resolver, wantPipeline: Boolean): Lookup {
        if (isIgnored(ref, wantPipeline)) return Lookup(null, Unresolved.Ignored)
        val r = Remotes.parse(ref, wantPipeline)
        var pending = false
        for (s in sources()) {
            if (s.type == SourceType.DIR) {
                val name = r.name ?: continue
                val version = (r as? Remote.Hub)?.version
                when (val l = fromDir(s, r.kind, name, version)) {
                    null -> pending = true
                    else -> l.resource?.let { return l }
                }
                continue
            }
            if (!Remotes.serves(s, r)) continue
            return fromCache(r, s)
        }
        return Lookup(null, if (pending) Unresolved.Pending else Unresolved.NoSource)
    }

    /**
     * Sources other than the winner that would serve [ref] (design §6.2): directory sources whose
     * index has the name, remote sources whose location matches. [foundIn] is the URL of the file
     * the ref resolved to; the source holding it (or, for fetched content, the first matching
     * remote source) is the winner. Uses only the in-memory indexes; never fetches.
     */
    fun alsoIn(ref: Ref, wantPipeline: Boolean, foundIn: String): List<Source> {
        val (kind, name, remote) = when (ref) {
            is Ref.Local -> Triple(if (wantPipeline) "Pipeline" else ref.kind ?: "Task", ref.name, null)
            is Ref.Resolver -> Remotes.parse(ref, wantPipeline).let { Triple(it.kind, it.name, it) }
        }
        val path = foundIn.removePrefix("file://")
        val candidates = sources().filter { s ->
            if (s.type == SourceType.DIR) name != null && dirIndexes[s.location.trim()]?.containsKey("$kind/$name") == true
            else remote != null && Remotes.serves(s, remote)
        }
        val winner = candidates.firstOrNull { it.type == SourceType.DIR && Remotes.under(it.location, path) }
            ?: candidates.firstOrNull { it.type != SourceType.DIR }.takeIf { Remotes.under(cacheRoot().toString(), path) }
        return candidates.filter { it != winner }
    }

    // ------------------------------------------------------------------ directories

    /** Null while the directory is being scanned. */
    private fun fromDir(s: Source, kind: String, name: String, version: String?): Lookup? {
        val root = s.location.trim()
        val index = dirIndexes[root] ?: run { scan(root); return null }
        val psi = PsiManager.getInstance(project)
        val fs = LocalFileSystem.getInstance()
        val candidates = index["$kind/$name"].orEmpty().flatMap { path ->
            val f = fs.findFileByNioFile(path)?.let { psi.findFile(it) } as? YAMLFile ?: return@flatMap emptyList()
            PsiLoader.load(f).map { it.resource }.filter { it.kind == kind && it.name == name }
        }
        return Lookup(Versions.pick(candidates, version), null)
    }

    private fun scan(root: String) {
        if (!scanning.add(root)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val quiet = !knownRoots.add(root)
            val started = if (quiet) null else SourceNotifications.notify(project, NotificationType.INFORMATION, "Scanning Tekton task source", listOf(root))
            try {
                val index = DirScanner.scan(Path.of(root))
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(root))
                dirIndexes[root] = index
                if (started != null) {
                    started.expire()
                    val count = index.values.sumOf { it.size }
                    SourceNotifications.notify(project, NotificationType.INFORMATION, "Scanned Tekton task source",
                        listOf("$root: ${plural(count, "Tekton resource")}"))
                }
            } catch (e: Exception) {
                LOG.info("Cannot scan task source $root", e)
                dirIndexes[root] = emptyMap()
                started?.expire()
                SourceNotifications.notify(project, NotificationType.WARNING, "Cannot scan Tekton task source",
                    listOf("$root: ${e.message ?: e.javaClass.simpleName}"), settingsLink = true)
            } finally {
                scanning.remove(root)
                changed()
            }
        }
    }

    // ------------------------------------------------------------------ remote

    private fun fromCache(r: Remote, s: Source): Lookup {
        val file = cacheFile(r)
        if (Files.isRegularFile(file)) {
            if (!r.immutable && r.cacheKey !in refreshed && !offline) enqueue(r, s)
            val vf = LocalFileSystem.getInstance().findFileByNioFile(file)
            val yaml = vf?.let { PsiManager.getInstance(project).findFile(it) } as? YAMLFile
                ?: return Lookup(null, Unresolved.Pending).also { refreshVfs(file) }
            val all = PsiLoader.load(yaml).map { it.resource }.filter { it.kind == r.kind }
            val found = all.firstOrNull { r.name == null || it.name == r.name }
            return Lookup(found, if (found != null) null else Unresolved.Failed("the fetched file has no ${r.kind}" + (r.name?.let { " '$it'" } ?: "")))
        }
        failures[r.cacheKey]?.let { return Lookup(null, Unresolved.Failed(it)) }
        if (offline) return Lookup(null, Unresolved.Failed("not cached, and offline mode is on"))
        enqueue(r, s)
        return Lookup(null, Unresolved.Pending)
    }

    private fun refreshVfs(file: Path) {
        ApplicationManager.getApplication().executeOnPooledThread {
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
            changed()
        }
    }

    private fun enqueue(r: Remote, s: Source) {
        if (!inFlight.add(r.cacheKey)) return
        queue += r to s
        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Fetching Tekton tasks", true) {
                override fun run(indicator: ProgressIndicator) = drain(indicator)
                override fun onCancel() = giveUp()
            })
        }, project.disposed)
    }

    private fun drain(indicator: ProgressIndicator) {
        if (queue.isEmpty()) return
        val fetcher = Fetcher()
        var any = false
        val started = SourceNotifications.notify(project, NotificationType.INFORMATION, "Fetching Tekton refs",
            queue.map { it.second.toString() }.distinct().map { "from $it" })
        val fetched = mutableListOf<String>()
        val failed = mutableListOf<String>()
        try {
            drainQueue(indicator, fetcher, fetched, failed) { any = true }
        } finally {
            started.expire()
            if (any) changed()
            if (fetched.isNotEmpty() || failed.isNotEmpty()) {
                val total = fetched.size + failed.size
                if (failed.isEmpty()) SourceNotifications.notify(project, NotificationType.INFORMATION, "Fetched ${plural(total, "Tekton ref")}", fetched)
                else SourceNotifications.notify(project, NotificationType.WARNING, "Could not fetch ${failed.size} of ${plural(total, "Tekton ref")}",
                    failed + fetched, settingsLink = true)
            }
        }
    }

    /** The user cancelled: report what is still queued as failed, so that it is not fetched again until a refresh. */
    private fun giveUp() {
        while (true) {
            val (r, _) = queue.poll() ?: break
            failures[r.cacheKey] = CANCELLED
            refreshed += r.cacheKey
            inFlight.remove(r.cacheKey)
        }
        changed()
    }

    private fun drainQueue(indicator: ProgressIndicator, fetcher: Fetcher, fetched: MutableList<String>, failed: MutableList<String>, onChange: () -> Unit) {
        while (true) {
            indicator.checkCanceled()
            val (r, s) = queue.poll() ?: break
            val what = "${r.name ?: Remotes.fileName(r) ?: r.cacheKey} from ${s.location}"
            indicator.text = "Fetching $what"
            try {
                val text = fetcher.fetch(r, s)
                val file = cacheFile(r)
                Files.createDirectories(file.parent)
                val old = if (Files.isRegularFile(file)) Files.readString(file) else null
                if (old != text) {
                    Files.writeString(file, text)
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)?.refresh(false, false)
                    onChange()
                    fetched += "✓ $what"
                } else fetched += "✓ $what (unchanged)"
                failures.remove(r.cacheKey)
            } catch (e: ProcessCanceledException) {
                failures[r.cacheKey] = CANCELLED; onChange()
                throw e
            } catch (e: Exception) { // whatever a server or a ref makes go wrong: a ref left unreported is fetched again and again
                if (e !is FetchException && e !is java.io.IOException) LOG.info("Cannot fetch $what", e)
                val why = e.message ?: e.javaClass.simpleName
                failures[r.cacheKey] = why; onChange()
                failed += "✗ $what: $why"
            } finally {
                refreshed += r.cacheKey
                inFlight.remove(r.cacheKey)
            }
        }
    }

    private fun plural(n: Int, what: String) = "$n $what" + if (n == 1) "" else "s"

    private fun cacheFile(r: Remote): Path {
        val hash = MessageDigest.getInstance("SHA-1").digest(r.cacheKey.toByteArray()).joinToString("") { "%02x".format(it) }
        val name = (r.name ?: Remotes.fileName(r)?.substringBeforeLast('.') ?: "resource")
            .replace(Regex("[^\\w.-]"), "_")
        return cacheRoot().resolve(hash.take(16)).resolve("$name.yaml")
    }

    // ------------------------------------------------------------------ invalidation

    /** Settings changed or the user asked for a refresh: rescan directories, refetch mutable refs. */
    fun refresh() {
        dirIndexes.clear()
        failures.clear()
        refreshed.clear()
        changed()
    }

    private fun changed() {
        tracker.incModificationCount()
        ApplicationManager.getApplication().invokeLater({
            DaemonCodeAnalyzer.getInstance(project).restart()
            project.messageBus.syncPublisher(TektonSourcesListener.TOPIC).sourcesChanged()
        }, project.disposed)
    }

    override fun dispose() {}

    companion object {
        private val LOG = logger<TektonSources>()
        private const val CANCELLED = "fetching was cancelled"

        fun getInstance(project: Project): TektonSources = project.service()

        fun cacheRoot(): Path = Path.of(PathManager.getSystemPath(), "tekton-viewer", "cache")

        /** Deletes all fetched content, then refreshes every open project. */
        fun clearCache() {
            cacheRoot().toFile().deleteRecursively()
            refreshAll()
        }

        fun refreshAll() = ProjectManager.getInstance().openProjects.forEach { getInstance(it).refresh() }
    }
}
