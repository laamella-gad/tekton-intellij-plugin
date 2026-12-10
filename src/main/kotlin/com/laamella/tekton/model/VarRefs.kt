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
}
