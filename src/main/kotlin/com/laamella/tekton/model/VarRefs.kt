package com.laamella.tekton.model

/** A `$(...)` reference found inside a scalar. Offsets are relative to the scalar text. */
sealed interface VarRef {
    val start: Int
    val end: Int
    val text: String

    data class Param(val name: String, val key: String?, val star: Boolean,
                     override val start: Int, override val end: Int, override val text: String) : VarRef

    data class TaskResult(val task: String, val result: String,
                          override val start: Int, override val end: Int, override val text: String) : VarRef

    data class TaskStatus(val task: String?, override val start: Int, override val end: Int, override val text: String) : VarRef

    data class Workspace(val name: String, val attr: String?,
                         override val start: Int, override val end: Int, override val text: String) : VarRef

    data class Context(val path: String, override val start: Int, override val end: Int, override val text: String) : VarRef

    /** Anything else (`results.x.path`, `steps.*`, `tt.params.*`, `body.*`, ...). */
    data class Other(val path: String, override val start: Int, override val end: Int, override val text: String) : VarRef
}

/** A reference Tekton will not substitute because it is malformed (TKN-S028, design §4.1). */
data class NearMiss(val start: Int, val end: Int, val text: String, val message: String, val weak: Boolean = false)

/** Small hand-written scanner for `$(...)` references (design §4.1). */
object VarRefs {
    /**
     * Like Tekton's unanchored substitution regexes: every `$(` is tried and matched up to the
     * first `)`, so refs nested in shell command substitution (`$(cat $(params.x))`) are found,
     * and an unclosed `$(` does not hide later refs.
     */
    fun find(s: String): List<VarRef> {
        val out = ArrayList<VarRef>()
        var i = 0
        while (true) {
            val at = s.indexOf("$(", i)
            if (at < 0) break
            // `$((` is shell arithmetic: skip it.
            if (at + 2 < s.length && s[at + 2] == '(') { i = at + 3; continue }
            val close = s.indexOf(')', at + 2)
            if (close < 0) break
            val inner = s.substring(at + 2, close)
            val ref = classify(inner, at, close + 1, s.substring(at, close + 1))
            if (ref != null) { out += ref; i = close + 1 } else i = at + 2
        }
        return out
    }

    // `inputs.params` is the legacy Task form, still substituted by Tekton.
    private val PARAM_BRACKET = Regex("""^(?:inputs\.)?params\[['"]([^'"]+)['"]](\[\*]|\[\d+])?$""")
    private val PARAM_DOT = Regex("""^(?:inputs\.)?params\.([A-Za-z0-9_-]+)(\[\*]|\[\d+]|\.([A-Za-z0-9_-]+))?$""")
    // `finally.t.results.r` is valid in Pipeline results.
    private val TASK_RESULT = Regex("""^(?:tasks|finally)\.([A-Za-z0-9_-]+)\.results\.([A-Za-z0-9_-]+)(\[.*]|\..*)?$""")
    // `tasks.t.reason` is an execution-status ref like `tasks.t.status`.
    private val TASK_STATUS = Regex("""^tasks\.(?:([A-Za-z0-9_-]+)\.)?(?:status|reason)$""")
    private val WORKSPACE = Regex("""^workspaces\.([A-Za-z0-9_-]+)(?:\.([A-Za-z]+))?$""")

    private fun classify(inner: String, start: Int, end: Int, text: String): VarRef? {
        if (inner.isEmpty() || inner != inner.trim()) return null
        PARAM_BRACKET.find(inner)?.let { m ->
            return VarRef.Param(m.groupValues[1], null, m.groupValues[2] == "[*]", start, end, text)
        }
        PARAM_DOT.find(inner)?.let { m ->
            val star = m.groupValues[2] == "[*]"
            val key = m.groupValues[3].ifEmpty { null }
            return VarRef.Param(m.groupValues[1], key, star, start, end, text)
        }
        TASK_STATUS.find(inner)?.let { m ->
            return VarRef.TaskStatus(m.groupValues[1].ifEmpty { null }, start, end, text)
        }
        TASK_RESULT.find(inner)?.let { m ->
            return VarRef.TaskResult(m.groupValues[1], m.groupValues[2], start, end, text)
        }
        WORKSPACE.find(inner)?.let { m ->
            return VarRef.Workspace(m.groupValues[1], m.groupValues[2].ifEmpty { null }, start, end, text)
        }
        if (inner.startsWith("context.")) return VarRef.Context(inner.removePrefix("context."), start, end, text)
        if (inner.any { it.isWhitespace() }) return null
        return VarRef.Other(inner, start, end, text)
    }

    private const val ROOTS = """(?:params|inputs\.params|tasks|finally|workspaces|context|results|steps|tt\.params)"""
    private const val PATH = """[A-Za-z0-9_.\-\[\]*'"]"""
    private val KNOWN_ROOTS = setOf("params", "inputs", "outputs", "tasks", "finally", "workspaces", "context", "results",
        "steps", "step", "tt", "body", "header", "extensions", "resources")
    private val SPELL_ROOTS = listOf("params", "tasks", "workspaces", "context", "results", "steps")

    /** Patterns in priority order; a later match overlapping an earlier one is dropped. */
    private val NEAR: List<Pair<Regex, (MatchResult) -> String?>> = listOf(
        Regex("""\$\(\(\s*$ROOTS\.$PATH+\s*\)\)""") to { _ -> "`\$((...))` is shell arithmetic; Tekton does not substitute a reference inside it" },
        Regex("""\$\{$ROOTS\.[^}\s]*}""") to { m -> "Tekton does not substitute `${m.value}`; write `\$(${m.value.drop(2).dropLast(1)})`" },
        Regex("""\{\{\s*$ROOTS\.[^}]*}}""") to { m -> "Tekton does not substitute `${m.value}`; write `\$(${m.value.drop(2).dropLast(2).trim()})`" },
        Regex("""(?<![${'$'}{])\{$ROOTS\.[^{}\s]*}(?!})""") to { m -> "Tekton does not substitute `${m.value}`; write `\$(${m.value.drop(1).dropLast(1)})`" },
        Regex("""\$$ROOTS\.$PATH*[A-Za-z0-9_\]*]""") to { m -> "Tekton does not substitute `${m.value}`; write `\$(${m.value.drop(1)})`" },
        Regex("""\$\(\s+$ROOTS\.[^)]*\)|\$\($ROOTS\.[^)\s]*\s+\)""") to { _ -> "Spaces inside `\$( )` stop Tekton from substituting this reference" },
        Regex("""\$\($ROOTS\.$PATH*\$\{?\w+}?$PATH*\)""") to { _ -> "Tekton does not expand shell variables inside `\$(...)`, so it leaves this reference as is (and the shell runs it as a command)" },
        Regex("""\$\($ROOTS\.$PATH+(?![A-Za-z0-9_.\-\[\]*'")])""") to { _ -> "Unclosed reference: Tekton needs the closing `)`" },
        Regex("""\$\(([A-Za-z]+)\.[^)\s]*\)""") to { m ->
            val root = m.groupValues[1]
            if (root in KNOWN_ROOTS || root.length < 4) null
            else SPELL_ROOTS.firstOrNull { distance(root, it) in 1..2 }?.let { "Unknown root `$root`: did you mean `$it`?" }
        },
    )
    private val BARE = Regex("""(?<![${'$'}\w])\$\{([A-Za-z_]\w*)}|(?<![${'$'}\w])\$([A-Za-z_]\w*)(?![\w(.{])""")

    /**
     * Malformed references in [s]. A bare `$x`/`${x}` is reported (weak) only when `x` is one of
     * [declaredParams] and the scalar is not a script, where it is a shell variable.
     */
    fun nearMisses(s: String, declaredParams: Set<String> = emptySet(), isScript: Boolean = false): List<NearMiss> {
        if (!s.contains('$') && !s.contains('{')) return emptyList()
        val out = ArrayList<NearMiss>()
        fun overlaps(a: Int, b: Int) = out.any { a < it.end && it.start < b }
        for ((i, pair) in NEAR.withIndex()) {
            val (re, msg) = pair
            for (m in re.findAll(s)) {
                if (overlaps(m.range.first, m.range.last + 1)) continue
                val text = msg(m) ?: continue
                out += NearMiss(m.range.first, m.range.last + 1, m.value, text, weak = i == 0)
            }
        }
        if (!isScript && declaredParams.isNotEmpty()) for (m in BARE.findAll(s)) {
            val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
            if (name in declaredParams && !overlaps(m.range.first, m.range.last + 1))
                out += NearMiss(m.range.first, m.range.last + 1, m.value,
                    "`${m.value}` is not substituted by Tekton; did you mean `\$(params.$name)`?", weak = true)
        }
        return out.sortedBy { it.start }
    }

    internal fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = t
            }
        }
        return d[b.length]
    }
}
