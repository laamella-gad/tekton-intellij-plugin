package com.laamella.tekton.ide

import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile

/**
 * Pipelines-as-Code support: PaC fetches the files named in the `pipelinesascode.tekton.dev/task`
 * and `.../pipeline` annotations of a PipelineRun and inlines them, so tasks referenced by name
 * from those files behave as embedded specs (propagated params and workspaces apply).
 */
object PipelinesAsCode {
    private val KEY = Regex("""pipelinesascode\.tekton\.dev/(task|pipeline)(-\d+)?""")

    /** Local file paths named by the PaC annotations. Remote URLs and Hub names are skipped. */
    fun paths(run: PipelineRun): List<String> = run.annotations.filterKeys { KEY.matches(it) }.values.flatMap { v ->
        v.trim().removePrefix("[").removeSuffix("]").split(',').map { it.trim().trim('"', '\'') }
    }.filter { !it.contains("://") && (it.endsWith(".yaml") || it.endsWith(".yml")) }

    /**
     * Resources from the annotated files. Paths are relative to the repository root, so each is
     * looked up from the run's folder upwards. Read action required.
     */
    fun resources(run: PipelineRun, context: PsiFile?): List<TektonResource> {
        val vf = context?.virtualFile ?: return emptyList()
        val psi = PsiManager.getInstance(context.project)
        return paths(run).flatMap { path ->
            generateSequence(vf.parent) { it.parent }.firstNotNullOfOrNull { it.findFileByRelativePath(path) }
                ?.let { psi.findFile(it) as? YAMLFile }
                ?.let { f -> PsiLoader.load(f).map { it.resource } } ?: emptyList()
        }
    }

    /** Replaces by-name refs to PaC-provided tasks with the inlined task. */
    fun inline(p: Pipeline, tasks: List<Task>): Pipeline {
        if (tasks.isEmpty()) return p
        val byName = tasks.associateBy { it.name }
        fun PipelineTask.inlined(): PipelineTask {
            val ref = (target as? TaskTarget.TaskByRef)?.ref as? Ref.Local ?: return this
            val t = byName[ref.name] ?: return this
            return copy(target = TaskTarget.InlineTask(t, "${t.name} (Pipelines-as-Code)"))
        }
        return p.copy(tasks = p.tasks.map { it.inlined() }, finally = p.finally.map { it.inlined() })
    }
}
