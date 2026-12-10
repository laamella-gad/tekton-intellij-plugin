package com.laamella.tekton.ide

import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiFile
import com.laamella.tekton.analysis.GraphBuilder
import com.laamella.tekton.analysis.PipelineGraph
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile

/** Project-level access to the model: graph building and local reference resolution. */
object TektonModel {
    private val TASK_KINDS = listOf("Task", "ClusterTask")
    private val PIPELINE_KINDS = listOf("Pipeline")

    /**
     * Resolution order for M1: same file, then the project index (design §6.2, first two steps).
     * Among resources sharing a name, [Versions.pick] decides.
     */
    fun resolver(project: Project, context: PsiFile?): TaskResolver {
        val local = (context as? YAMLFile)?.let { f -> TaskResolver.of(PsiLoader.load(f).map { it.resource }) } ?: TaskResolver.NONE
        return TaskResolver { ref, wantPipeline ->
            local.resolve(ref, wantPipeline) ?: Versions.pick(
                TektonResourceIndex.findAll(project, if (wantPipeline) PIPELINE_KINDS else ref.kind?.let { listOf(it) } ?: TASK_KINDS, ref.name),
                ref.version,
                context?.virtualFile?.url,
            )
        }
    }

    /** The pipeline shown for a selectable resource: the Pipeline itself, or the one behind a PipelineRun. */
    fun pipelineOf(project: Project, r: TektonResource, context: PsiFile?): Pipeline? = when (r) {
        is Pipeline -> r
        is PipelineRun -> {
            val pac = PipelinesAsCode.resources(r, context)
            val p = r.effectivePipelineSpec
                ?: (r.pipelineRef as? Ref.Local)?.let { ref ->
                    pac.filterIsInstance<Pipeline>().firstOrNull { it.name == ref.name }
                        ?: resolver(project, context).resolve(ref, true) as? Pipeline
                }
            p?.let { PipelinesAsCode.inline(it, pac.filterIsInstance<Task>()) }
        }
        else -> null
    }

    fun graph(project: Project, pipeline: Pipeline, context: PsiFile?): PipelineGraph =
        GraphBuilder.build(pipeline, resolver(project, context))

    fun navigate(project: Project, src: SourceRef?, focus: Boolean = true) {
        if (src == null || src.file.isEmpty()) return
        val vf = VirtualFileManager.getInstance().findFileByUrl(src.file) ?: return
        OpenFileDescriptor(project, vf, src.startOffset).navigate(focus)
    }
}
