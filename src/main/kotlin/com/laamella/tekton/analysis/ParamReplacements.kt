package com.laamella.tekton.analysis

import com.laamella.tekton.model.ParamSpec
import com.laamella.tekton.model.ParamType
import com.laamella.tekton.model.Value

/**
 * How Tekton replaces pipeline params before a run (tektoncd/pipeline
 * `pkg/reconciler/pipelinerun/resources/apply.go`). [pipeline]'s params carry the PipelineRun's
 * values as their defaults when a run is shown ([ParamSpec.fromRun]).
 * Replacement is plain text, one pass (`internal/substitution/replacements.go` 30-39).
 */
object ParamReplacements {
    private const val MAX_DEPTH = 10 // apply.go maxParamReferenceDepth

    private fun keys(name: String) = listOf("params.$name", "params[\"$name\"]", "params['$name']")

    /**
     * The string replacements of `ApplyParameters`: the PipelineRun's values as is (`paramsFromPipelineRun`
     * 131-166), else the defaults (`buildUnresolved*ParamDefaults` 168-262), string defaults resolved
     * recursively (`resolveStringParamRecursively` 267-327), array items as `name[i]` (`resolveArrayParam`
     * 353-365) and object keys as `name.key` (`resolveObjectParam` 374-387), under the patterns
     * `params.x`, `params["x"]`, `params['x']` (`paramPatterns` 44-48). None when Tekton would fail to resolve the
     * defaults (a cycle, an undefined reference or too deep a chain), since the run then fails.
     */
    fun pipeline(params: List<ParamSpec>): Replacements {
        val resolved = HashMap<String, String>()
        val arrays = HashMap<String, List<String>>()
        val objects = HashMap<String, Map<String, String>>()
        // paramsFromPipelineRun: the run's values as written; object keys only as params.x.k
        for (p in params.filter { it.fromRun }) when (val v = p.default) {
            is Value.Str -> keys(p.name).forEach { resolved[it] = v.text }
            is Value.Arr -> keys(p.name).forEach { k ->
                v.items.forEachIndexed { i, s -> resolved["$k[$i]"] = s.text }
                arrays[k] = v.items.map { it.text }
            }
            is Value.Obj -> {
                v.entries.forEach { (k, s) -> resolved["params.${p.name}.$k"] = s.text }
                keys(p.name).forEach { objects[it] = v.entries.mapValues { e -> e.value.text } }
            }
            null -> {}
        }
        val defaults = params.filter { !it.fromRun }
        val unresolved = HashMap<String, String>()
        defaults.filter { it.type == ParamType.STRING }.forEach { p ->
            (p.default as? Value.Str)?.let { d -> keys(p.name).forEach { unresolved[it] = d.text } }
        }
        fun resolve(key: String, value: String, visiting: Set<String>, depth: Int): Boolean {
            if (key in visiting || depth > MAX_DEPTH) return false
            for (ref in PARAM_REF.findAll(value).map { it.groupValues[1] }) {
                if (ref in resolved) continue
                val next = unresolved[ref] ?: return false
                if (!resolve(ref, next, visiting + key, depth + 1)) return false
            }
            resolved[key] = replace(value, resolved)
            return true
        }
        for ((key, value) in unresolved) if (key !in resolved && !resolve(key, value, emptySet(), 0)) return Replacements()
        for (p in defaults) for (key in keys(p.name)) when (val d = p.default) {
            is Value.Arr -> if (p.type == ParamType.ARRAY) {
                val items = d.items.map { replace(it.text, resolved) }
                items.forEachIndexed { i, s -> resolved["$key[$i]"] = s }
                arrays[key] = items
            }
            is Value.Obj -> if (p.type == ParamType.OBJECT) {
                val entries = d.entries.mapValues { replace(it.value.text, resolved) }
                entries.forEach { (k, s) -> resolved["$key.$k"] = s }
                objects[key] = entries
            }
            else -> {}
        }
        return Replacements(resolved, arrays, objects)
    }

    /** The string, array and object replacements `ApplyParameters` ends with (`apply.go` 126-128). */
    data class Replacements(
        val strings: Map<String, String> = emptyMap(),
        val arrays: Map<String, List<String>> = emptyMap(),
        val objects: Map<String, Map<String, String>> = emptyMap(),
    )

    /** `^$(…)$` (`pkg/apis/pipeline/v1/resultref.go:49`). */
    private val EXACT = Regex("""\$\([_a-zA-Z0-9.-]+(\.[_a-zA-Z0-9.-]+)*(\[([0-9]+|\*)])?\)""")

    /**
     * A param value with [r] applied, as `ParamValue.ApplyReplacements` does (`pkg/apis/pipeline/v1/param_types.go`
     * 563-618): an array item or a whole string that is exactly `$(params.x)` or `$(params.x[*])` of an array
     * becomes its items (`internal/substitution/replacements.go` `ApplyArrayReplacements` 40-61), such a string
     * of an object becomes the object, and everything else gets the string replacements.
     */
    fun apply(v: Value, r: Replacements): Value = when (v) {
        is Value.Str -> {
            val key = v.text.removePrefix("$(").removeSuffix(")").removeSuffix("[*]")
            when {
                !EXACT.matches(v.text) -> v.copy(text = replace(v.text, r.strings))
                key in r.objects -> Value.Obj(r.objects.getValue(key).mapValues { Value.Str(it.value, v.source) }, v.source)
                key in r.arrays -> Value.Arr(r.arrays.getValue(key).map { Value.Str(it, v.source) }, v.source)
                else -> v.copy(text = replace(v.text, r.strings))
            }
        }
        is Value.Arr -> v.copy(items = v.items.flatMap { item ->
            val array = r.arrays.entries.firstOrNull { (k, _) -> item.text == "\$($k)" || item.text == "\$($k[*])" }?.value
            array?.map { Value.Str(it, item.source) } ?: listOf(item.copy(text = replace(item.text, r.strings)))
        })
        is Value.Obj -> v.copy(entries = v.entries.mapValues { (_, s) -> s.copy(text = replace(s.text, r.strings)) })
    }

    /**
     * `$(params.…)` references in a default, as keys: `extractParamReferences` (`apply.go` 329-343) takes the
     * matches of `VariableSubstitutionRegex` (`pkg/apis/pipeline/v1/resultref.go:46`) that start with `params.`.
     */
    private val PARAM_REF = Regex("""\$\(((params\.[_a-zA-Z0-9.-]+)(\.[_a-zA-Z0-9.-]+)*(\[([0-9]+|\*)])?)\)""")

    /** One pass, leftmost first, never rescanning what was put in. */
    fun replace(text: String, replacements: Map<String, String>): String {
        if (replacements.isEmpty() || !text.contains("$(")) return text
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text.startsWith("$(", i)) {
                val close = text.indexOf(')', i + 2)
                val value = if (close > 0) replacements[text.substring(i + 2, close)] else null
                if (value != null) {
                    out.append(value)
                    i = close + 1
                    continue
                }
            }
            out.append(text[i++])
        }
        return out.toString()
    }

    private val REFERENCE = Regex("""\$\([^()]*\)""")

    /** [text] with every reference left in it shortened to `$(…)`, for values only known at run time. */
    fun shorten(text: String): String = text.replace(REFERENCE) { "\$(…)" }
}
