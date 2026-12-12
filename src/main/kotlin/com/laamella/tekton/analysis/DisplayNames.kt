package com.laamella.tekton.analysis

import com.laamella.tekton.model.ParamSpec
import com.laamella.tekton.model.ParamType
import com.laamella.tekton.model.PipelineTask
import com.laamella.tekton.model.Value

/**
 * The name Tekton shows for a pipeline task's TaskRun (`childReferences[].displayName`), as far as
 * it is known before the run. Follows tektoncd/pipeline `pkg/reconciler/pipelinerun/resources`:
 *
 * 1. `apply.go` `ApplyParameters` (89-129) replaces pipeline params ([ParamReplacements.pipeline])
 *    in the `displayName` of tasks that are not matrixed (`replaceVariablesInPipelineTasks`, 553-569).
 * 2. `pipelinerunstate.go` `getDisplayName` (310-361) then replaces `params.x` with the string
 *    params of the PipelineRun and of the TaskRun, i.e. those the pipeline task passes, after step 1
 *    replaced pipeline params in them (also for matrixed tasks). Matrix values differ per TaskRun
 *    and stay as written.
 * 3. A matrixed task's name becomes the names of the matching `matrix.include` entries (also
 *    `getDisplayName`); which match depends on the combination, so they are listed, not chosen.
 *
 * Context variables, results and task status are filled in at run time (`ApplyContexts`,
 * `ApplyTaskResults`, `ApplyPipelineTaskStateContext`) and stay as written.
 */
object DisplayNames {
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
        val pipeline = ParamReplacements.pipeline(pipelineParams).strings
        // replaceVariablesInPipelineTasks: params always, displayName only when not matrixed
        val first = if (pt.matrix == null) ParamReplacements.replace(written, pipeline) else written
        // getDisplayName: the run's string params, then the TaskRun's, as params.x only
        val taskRun = HashMap<String, String>()
        pipelineParams.filter { it.fromRun }.forEach { p -> (p.default as? Value.Str)?.let { taskRun["params.${p.name}"] = it.text } }
        pt.params.forEach { p -> (p.value as? Value.Str)?.let { taskRun["params.${p.name}"] = ParamReplacements.replace(it.text, pipeline) } }
        return ParamReplacements.replace(first, taskRun)
    }
}
