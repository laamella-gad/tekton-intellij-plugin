package com.laamella.tekton.ide.usages

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiManager
import com.intellij.util.concurrency.annotations.RequiresReadLock
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.ide.graph.GraphTarget
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.*

/**
 * One place in the project that refers to a Task, ClusterTask or StepAction (design §8.5).
 * [at] is the ref in the YAML; [graph] and [node] say where it shows in a pipeline graph, when it does.
 */
data class Usage(val label: String, val at: SourceRef, val graph: GraphTarget? = null, val node: String? = null)

/**
 * Finds the users of a Task, ClusterTask or StepAction among the project's YAML: pipeline tasks (also in
 * embedded `pipelineSpec`s and in PipelineRuns and TriggerTemplates), TaskRuns, and Task steps. A by-name
 * ref counts only when it resolves to that resource the way the graph resolves it ([TektonModel.lookup]
 * from the ref's own file), so a same-named copy elsewhere is not a use.
 */
object TektonUsages {
    val KINDS = setOf("Task", "ClusterTask", "StepAction")

    private val USER_KINDS = setOf("Pipeline", "PipelineRun", "Task", "ClusterTask", "TaskRun", "TriggerTemplate")

    @RequiresReadLock
    fun of(project: Project, target: TektonResource): List<Usage> {
        val wantStep = target is StepAction
        val lookups = HashMap<String, ((Ref, Boolean) -> com.laamella.tekton.ide.sources.TektonSources.Lookup)?>()
        fun lookupIn(url: String) = lookups.getOrPut(url) {
            VirtualFileManager.getInstance().findFileByUrl(url)?.let { PsiManager.getInstance(project).findFile(it) }
                ?.let { TektonModel.lookup(project, it) }
        }
        fun isTarget(ref: Ref?): Boolean {
            if (ref !is Ref.Local || ref.name != target.name) return false
            val found = lookupIn(ref.source.file)?.invoke(ref, false)?.resource ?: return false
            return found.kind == target.kind && found.name == target.name && found.source.file == target.source.file
        }
        val out = ArrayList<Usage>()

        fun steps(owner: String, task: Task) {
            if (!wantStep) return
            task.steps.forEachIndexed { i, s ->
                if (isTarget(s.ref)) out += Usage("$owner › step ${s.name ?: (i + 1).toString()}", s.ref!!.source)
            }
        }
        /** [graph] is set for a pipeline shown in a graph tab, so its tasks can be selected there. */
        fun pipeline(owner: String, p: Pipeline, graph: GraphTarget?) {
            p.allTasks.forEach { pt ->
                when (val t = pt.target) {
                    is TaskTarget.TaskByRef -> if (!wantStep && isTarget(t.ref)) out += Usage("$owner › ${pt.name}", t.ref.source, graph, pt.name)
                    is TaskTarget.InlineTask -> steps("$owner › ${pt.name}", t.spec)
                    is TaskTarget.InlinePipeline -> pipeline("$owner › ${pt.name}", t.spec, null)
                    else -> {}
                }
            }
        }
        fun taskRun(owner: String, r: TaskRun) {
            if (!wantStep && isTarget(r.taskRef)) out += Usage(owner, r.taskRef!!.source)
            r.taskSpec?.let { steps(owner, it) }
        }

        for (r in TektonResourceIndex.all(project, USER_KINDS).map { it.resource }) {
            val self = "${r.kind} ${r.name}"
            when (r) {
                is Pipeline -> pipeline(self, r, GraphTarget(r.kind, r.name, r.source.file))
                is PipelineRun -> r.pipelineSpec?.let { pipeline(self, it, GraphTarget(r.kind, r.name, r.source.file)) }
                is Task -> steps(self, r)
                is TaskRun -> taskRun(self, r)
                is TriggerTemplate -> r.templates.forEach { rt ->
                    val owner = "$self › ${rt.kind ?: "?"} ${rt.resource?.name ?: ""}".trimEnd()
                    when (val res = rt.resource) {
                        is PipelineRun -> res.pipelineSpec?.let { pipeline(owner, it, null) }
                        is TaskRun -> taskRun(owner, res)
                        else -> {}
                    }
                }
                else -> {}
            }
        }
        return out.distinct()
    }
}
