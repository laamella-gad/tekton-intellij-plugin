package com.laamella.tekton.analysis

import com.laamella.tekton.model.ParamSpec
import com.laamella.tekton.model.ParamType
import com.laamella.tekton.model.PipelineTask
import com.laamella.tekton.model.Value

/**
 * The name Tekton shows for a pipeline task's TaskRun (`childReferences[].displayName`), as far as
 * it is known before the run. Follows tektoncd/pipeline `pkg/reconciler/pipelinerun/resources`:
 *
 * 1. `apply.go` `ApplyParameters` (89-129) replaces pipeline params in the `displayName` of tasks
 *    that are not matrixed (`replaceVariablesInPipelineTasks`, 553-569). The replacements are the
 *    PipelineRun's values, else the defaults (`paramsFromPipelineRun` 131-166,
 *    `buildUnresolved*ParamDefaults` 168-262), string defaults resolved recursively
 *    (`resolveStringParamRecursively` 267-327), array items as `name[i]` (`resolveArrayParam`
 *    353-365) and object keys as `name.key` (`resolveObjectParam` 374-387), each under the
 *    patterns `params.x`, `params["x"]`, `params['x']` (`paramPatterns` 44-48).
 * 2. `pipelinerunstate.go` `getDisplayName` (310-361) then replaces `params.x` with the string
 *    params of the PipelineRun and of the TaskRun, i.e. those the pipeline task passes, after step 1
 *    replaced pipeline params in them (also for matrixed tasks). Matrix values differ per TaskRun
 *    and stay as written.
 * 3. A matrixed task's name becomes the names of the matching `matrix.include` entries (also
 *    `getDisplayName`); which match depends on the combination, so they are listed, not chosen.
 *
 * Context variables, results and task status are filled in at run time (`ApplyContexts`,
 * `ApplyTaskResults`, `ApplyPipelineTaskStateContext`) and stay as written.
 * Replacement is plain text, one pass (`internal/substitution/replacements.go` 30-39).
 */
object DisplayNames {
    private const val MAX_DEPTH = 10 // apply.go maxParamReferenceDepth

    /** [PipelineTask.texts] path of `displayName`. */
    private const val PATH = "displayName"
    private val INCLUDE_NAME = Regex("""matrix\.include\.\d+\.name""")

    /** The `displayName` as written, or null. */
    fun written(pt: PipelineTask): String? = pt.texts.firstOrNull { it.path == PATH }?.text?.takeIf { it.isNotEmpty() }

    /** The `matrix.include[].name`s as written. */
    fun includeNames(pt: PipelineTask): List<String> = pt.texts.filter { INCLUDE_NAME.matches(it.path) }.map { it.text }.filter { it.isNotEmpty() }

    /** [pipelineParams] carry the PipelineRun's values as their defaults when a run is shown ([ParamSpec.fromRun]). */
    fun of(pt: PipelineTask, pipelineParams: List<ParamSpec>): String? {
        val written = written(pt) ?: return null
        val pipeline = pipelineValues(pipelineParams)
        // replaceVariablesInPipelineTasks: params always, displayName only when not matrixed
        val first = if (pt.matrix == null) replace(written, pipeline) else written
        // getDisplayName: the run's string params, then the TaskRun's, as params.x only
        val taskRun = HashMap<String, String>()
        pipelineParams.filter { it.fromRun }.forEach { p -> (p.default as? Value.Str)?.let { taskRun["params.${p.name}"] = it.text } }
        pt.params.forEach { p -> (p.value as? Value.Str)?.let { taskRun["params.${p.name}"] = replace(it.text, pipeline) } }
        return replace(first, taskRun)
    }

    private fun keys(name: String) = listOf("params.$name", "params[\"$name\"]", "params['$name']")

    /**
     * The string replacements of `ApplyParameters`, or none when Tekton would fail to resolve the
     * defaults (a cycle, an undefined reference or too deep a chain), since the run then fails.
     */
    private fun pipelineValues(params: List<ParamSpec>): Map<String, String> {
        val resolved = HashMap<String, String>()
        // paramsFromPipelineRun: the run's values as written; object keys only as params.x.k
        for (p in params.filter { it.fromRun }) when (val v = p.default) {
            is Value.Str -> keys(p.name).forEach { resolved[it] = v.text }
            is Value.Arr -> keys(p.name).forEach { k -> v.items.forEachIndexed { i, s -> resolved["$k[$i]"] = s.text } }
            is Value.Obj -> v.entries.forEach { (k, s) -> resolved["params.${p.name}.$k"] = s.text }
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
        for ((key, value) in unresolved) if (key !in resolved && !resolve(key, value, emptySet(), 0)) return emptyMap()
        for (p in defaults) for (key in keys(p.name)) when (val d = p.default) {
            is Value.Arr -> if (p.type == ParamType.ARRAY) d.items.forEachIndexed { i, s -> resolved["$key[$i]"] = replace(s.text, resolved) }
            is Value.Obj -> if (p.type == ParamType.OBJECT) d.entries.forEach { (k, s) -> resolved["$key.$k"] = replace(s.text, resolved) }
            else -> {}
        }
        return resolved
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
}
