package com.laamella.tekton.sources

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Finds the Tekton resources under a directory source by a quick text scan (top-level `kind:` and
 * `metadata.name` per YAML document), so a large catalog is indexed without parsing every file.
 * The IDE parses only the files a ref picks.
 */
object DirScanner {
    private val KIND = Regex("""^kind:\s*["']?(\w+)""")
    private val API = Regex("""^apiVersion:\s*["']?tekton\.dev/""")
    private val NAME = Regex("""^\s+name:\s*["']?([\w.-]+)""")
    private val KINDS = setOf("Task", "Pipeline", "StepAction", "ClusterTask")
    private const val MAX_FILES = 20_000

    /** `Kind/name` → files declaring it, in path order. */
    fun scan(root: Path): Map<String, List<Path>> {
        val out = HashMap<String, MutableList<Path>>()
        if (!Files.isDirectory(root)) return out
        var count = 0
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != root && (dir.fileName.toString().startsWith(".") || dir.fileName.toString() == "node_modules")) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val n = file.fileName.toString()
                if (!attrs.isRegularFile || !(n.endsWith(".yaml") || n.endsWith(".yml")) || attrs.size() > 2_000_000) return FileVisitResult.CONTINUE
                if (++count > MAX_FILES) return FileVisitResult.TERMINATE
                val text = runCatching { Files.readString(file) }.getOrNull() ?: return FileVisitResult.CONTINUE
                for (key in keys(text)) out.getOrPut(key) { ArrayList() }.add(file)
                return FileVisitResult.CONTINUE
            }
        })
        out.values.forEach { it.sort() }
        return out
    }

    /** `Kind/name` of every Tekton document in [text]. */
    fun keys(text: String): List<String> {
        if (!text.contains("tekton.dev/")) return emptyList()
        return text.split(Regex("""(?m)^---.*$""")).mapNotNull { doc ->
            val lines = doc.lines()
            if (lines.none { API.containsMatchIn(it) }) return@mapNotNull null
            val kind = lines.firstNotNullOfOrNull { KIND.find(it)?.groupValues?.get(1) }?.takeIf { it in KINDS } ?: return@mapNotNull null
            val meta = lines.indexOfFirst { it.startsWith("metadata:") }.takeIf { it >= 0 } ?: return@mapNotNull null
            val children = lines.drop(meta + 1).takeWhile { it.isBlank() || it.startsWith(" ") || it.trimStart().startsWith("#") }
                .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            val indent = children.firstOrNull()?.let { it.length - it.trimStart().length } ?: return@mapNotNull null
            val name = children.filter { it.length - it.trimStart().length == indent }
                .firstNotNullOfOrNull { NAME.find(it)?.groupValues?.get(1) } ?: return@mapNotNull null
            "$kind/$name"
        }
    }
}
