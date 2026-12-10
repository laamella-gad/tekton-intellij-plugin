package com.laamella.tekton.ide

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile

/**
 * Pipelines-as-Code support, following PaC's `pkg/resolve`: before a PipelineRun from `.tekton/`
 * is submitted, PaC inlines every Task and Pipeline it knows by name — all Tasks/Pipelines in the
 * `.tekton/` folder, plus files named in the `pipelinesascode.tekton.dev/task(-N)` and
 * `.../pipeline` annotations of the run and of its pipeline (annotation entries win on a name
 * clash). Inlined specs are embedded specs to Tekton, so propagated params and workspaces apply.
 */
object PipelinesAsCode {
    private val TASK_KEY = Regex("""pipelinesascode\.tekton\.dev/task(-[0-9]+)?""")
    private const val PIPELINE_KEY = "pipelinesascode.tekton.dev/pipeline"

    /** Annotation values that name repository files. Remote URLs and Hub names (no `/`) are skipped. */
    fun paths(annotations: Map<String, String>): List<String> =
        annotations.filterKeys { TASK_KEY.matches(it) || it == PIPELINE_KEY }.values.flatMap { v ->
            v.trim().removePrefix("[").removeSuffix("]").split(',').map { it.trim().trim('"', '\'') }
        }.filter { it.contains('/') && !it.contains("://") }

    fun paths(run: PipelineRun): List<String> = paths(run.annotations)

    /** The `.tekton` folder a file lives in, if any. */
    fun tektonDir(file: VirtualFile?): VirtualFile? = generateSequence(file?.parent) { it.parent }.firstOrNull { it.name == ".tekton" }

    /** Whether PaC would process this run: it lives in `.tekton/` or carries PaC annotations. */
    fun applies(run: PipelineRun, context: PsiFile?): Boolean =
        tektonDir(context?.virtualFile) != null || paths(run).isNotEmpty()

    /**
     * Resources PaC would inline for [run]: annotated files first (they win), then everything in
     * `.tekton/`. Paths are repository-root relative, so each is looked up from the run's folder
     * upwards. Read action required.
     */
    fun resources(run: PipelineRun, context: PsiFile?): List<TektonResource> {
        val vf = context?.virtualFile ?: return emptyList()
        val psi = PsiManager.getInstance(context.project)
        fun load(f: VirtualFile) = (psi.findFile(f) as? YAMLFile)?.let { y -> PsiLoader.load(y).map { it.resource } } ?: emptyList()
        fun annotated(annotations: Map<String, String>) = paths(annotations).flatMap { path ->
            generateSequence(vf.parent) { it.parent }.firstNotNullOfOrNull { it.findFileByRelativePath(path) }?.let(::load) ?: emptyList()
        }
        val fromRun = annotated(run.annotations)
        val folder = ArrayList<TektonResource>()
        tektonDir(vf)?.let { dir ->
            VfsUtilCore.iterateChildrenRecursively(dir, null) { f ->
                if (!f.isDirectory && (f.extension == "yaml" || f.extension == "yml")) folder += load(f)
                true
            }
        }
        val pipelineName = (run.pipelineRef as? Ref.Local)?.name
        val pipeline = (fromRun + folder).filterIsInstance<Pipeline>().firstOrNull { it.name == pipelineName }
        val fromPipeline = pipeline?.let { annotated(it.annotations) } ?: emptyList()
        // First by name wins: run annotations, pipeline annotations, then the folder.
        return (fromRun + fromPipeline + folder).filter { it is Task || it is Pipeline }.distinctBy { it.kind to it.name }
    }

    /**
     * Replaces by-name task refs (no resolver, not ClusterTask) with the PaC-provided Task, as
     * PaC's `inlineTasks` does.
     */
    fun inline(p: Pipeline, tasks: List<Task>): Pipeline {
        if (tasks.isEmpty()) return p
        val byName = tasks.associateBy { it.name }
        fun PipelineTask.inlined(): PipelineTask {
            val ref = (target as? TaskTarget.TaskByRef)?.ref as? Ref.Local ?: return this
            if (ref.kind == "ClusterTask") return this
            val t = byName[ref.name] ?: return this
            return copy(target = TaskTarget.InlineTask(t, "${t.name} (Pipelines-as-Code)"))
        }
        return p.copy(tasks = p.tasks.map { it.inlined() }, finally = p.finally.map { it.inlined() })
    }
}
