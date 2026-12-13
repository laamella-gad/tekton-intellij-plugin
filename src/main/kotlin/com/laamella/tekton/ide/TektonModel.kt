package com.laamella.tekton.ide

import com.laamella.tekton.analysis.Finding
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiFile
import com.laamella.tekton.analysis.GraphBuilder
import com.laamella.tekton.analysis.PipelineGraph
import com.laamella.tekton.analysis.TriggerGraphBuilder
import com.laamella.tekton.ide.lint.TektonLint
import com.laamella.tekton.ide.sources.TektonSources
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile

/** Project-level access to the model: graph building and local reference resolution. */
object TektonModel {
    private val PIPELINE_KINDS = listOf("Pipeline")

    /**
     * Resolution order (design §6.2): same file, the project index, then the task sources.
     * Among resources sharing a name, [Versions.pick] decides.
     */
    fun resolver(project: Project, context: PsiFile?): TaskResolver {
        val lookup = lookup(project, context)
        val sources = TektonSources.getInstance(project)
        return object : TaskResolver {
            override fun resolve(ref: Ref, wantPipeline: Boolean) = lookup(ref, wantPipeline).resource
            override fun whyNot(ref: Ref, wantPipeline: Boolean) = lookup(ref, wantPipeline).why
            override fun alsoIn(ref: Ref, wantPipeline: Boolean, found: TektonResource) =
                sources.alsoIn(ref, wantPipeline, found.source.file).map { it.toString() }

            override fun ambiguous(ref: Ref, wantPipeline: Boolean, found: TektonResource): List<String> {
                if (ref !is Ref.Local || found.source.file == context?.virtualFile?.url) return emptyList()
                val all = TektonResourceIndex.findAll(project, if (wantPipeline) PIPELINE_KINDS else listOf(ref.kind ?: "Task"), ref.name)
                val ties = Versions.ties(all, ref.version, context?.virtualFile?.url, found)
                return if (ties.isEmpty()) emptyList() else (listOf(found) + ties).map { label(project, it.source.file) }
            }
        }
    }

    /** A file URL as a path relative to the project, or the full path outside it. */
    private fun label(project: Project, url: String): String {
        val path = VfsUtilCore.urlToPath(url)
        val base = project.basePath ?: return path
        return if (path.startsWith("$base/")) path.removePrefix("$base/") else path
    }

    /**
     * Looks refs up as [resolver] does, but gives the resource and the reason there is none from one
     * lookup, so a scan or fetch finishing in between cannot make them disagree. Read action required.
     */
    fun lookup(project: Project, context: PsiFile?): (Ref, Boolean) -> TektonSources.Lookup {
        val local = (context as? YAMLFile)?.let { f -> TaskResolver.of(PsiLoader.load(f).map { it.resource }) } ?: TaskResolver.NONE
        val sources = TektonSources.getInstance(project)
        fun inProject(ref: Ref.Local, wantPipeline: Boolean) = local.resolve(ref, wantPipeline) ?: Versions.pick(
            TektonResourceIndex.findAll(project, if (wantPipeline) PIPELINE_KINDS else listOf(ref.kind ?: "Task"), ref.name),
            ref.version,
            context?.virtualFile?.url,
        )
        fun lookup(ref: Ref, wantPipeline: Boolean): TektonSources.Lookup = when (ref) {
            is Ref.Local -> inProject(ref, wantPipeline)?.let { TektonSources.Lookup(it, null) } ?: sources.resolveLocal(ref, wantPipeline)
            is Ref.Resolver -> sources.resolveRemote(ref, wantPipeline)
        }
        return ::lookup
    }

    /** The pipeline shown for a selectable resource: the Pipeline itself, or the one behind a PipelineRun. */
    fun pipelineOf(project: Project, r: TektonResource, context: PsiFile?): Pipeline? = when (r) {
        is Pipeline -> r
        is PipelineRun -> {
            val pac = if (PipelinesAsCode.applies(r, context)) PipelinesAsCode.resources(r, context) else emptyList()
            // PaC also inlines a by-name pipelineRef, so the run's params and workspaces propagate.
            val pacPipeline = (r.pipelineRef as? Ref.Local)?.let { ref -> pac.filterIsInstance<Pipeline>().firstOrNull { it.name == ref.name } }
            val p = r.effectivePipelineSpec
                ?: pacPipeline?.let { r.copy(pipelineSpec = it).effectivePipelineSpec }
                ?: (r.pipelineRef as? Ref.Local)?.let { ref -> resolver(project, context).resolve(ref, true) as? Pipeline }
            p?.let { withRunValues(PipelinesAsCode.inline(it, pac.filterIsInstance<Task>()), r) }
        }
        else -> null
    }

    /** The params' starting values as seen from [run]: what the run passes replaces the default. */
    private fun withRunValues(p: Pipeline, run: PipelineRun): Pipeline {
        val passed = run.params.associateBy { it.name }
        if (passed.isEmpty()) return p
        return p.copy(params = p.params.map { spec ->
            passed[spec.name]?.let { pv ->
                // Tekton completes a passed object with the keys of the default.
                val v = pv.value
                val d = spec.default
                val value = if (v is Value.Obj && d is Value.Obj) v.copy(entries = d.entries + v.entries) else v
                spec.copy(default = value, description = "set by PipelineRun ${run.name}", fromRun = true)
            } ?: spec
        })
    }

    /** The pipeline graph, with the lint findings of the pipeline's file as badges. Read action required. */
    fun graph(project: Project, pipeline: Pipeline, context: PsiFile?): PipelineGraph =
        GraphBuilder.build(pipeline, resolver(project, context), findings(project, listOf(pipeline.source.file)))

    /** Kinds shown in the trigger view (design §8.4). */
    val TRIGGER_KINDS = setOf("EventListener", "Trigger", "TriggerTemplate", "TriggerBinding", "ClusterTriggerBinding")

    /**
     * The trigger view (design §8.4) starting at [root], one of [TRIGGER_KINDS], with the lint findings of
     * every file it shows as badges. Read action required.
     */
    fun triggerGraph(project: Project, root: TektonResource, context: PsiFile?): PipelineGraph {
        val resolver = resolver(project, context)
        fun <T : TektonResource> all(kind: String, type: Class<T>): List<T> =
            TektonResourceIndex.all(project, setOf(kind)).map { it.resource }.filterIsInstance(type)
                .ifEmpty { (context as? YAMLFile)?.let { f -> PsiLoader.load(f).map { it.resource }.filterIsInstance(type) } ?: emptyList() }
        val triggers = all("Trigger", Trigger::class.java)
        val listeners = all("EventListener", EventListener::class.java)
        val bare = TriggerGraphBuilder.build(root, resolver, triggers, listeners, emptyList())
        val files = bare.nodes.mapNotNull { it.source?.file } + root.source.file
        return TriggerGraphBuilder.build(root, resolver, triggers, listeners, findings(project, files))
    }

    private fun findings(project: Project, files: List<String>): List<Finding> {
        val psi = com.intellij.psi.PsiManager.getInstance(project)
        return files.distinct().flatMap { url ->
            val vf = VirtualFileManager.getInstance().findFileByUrl(url) ?: return@flatMap emptyList()
            (psi.findFile(vf) as? YAMLFile)?.let { TektonLint.findings(it) } ?: emptyList()
        }
    }

    fun navigate(project: Project, src: SourceRef?, focus: Boolean = true) {
        if (src == null || src.file.isEmpty()) return
        val vf = VirtualFileManager.getInstance().findFileByUrl(src.file) ?: return
        OpenFileDescriptor(project, vf, src.startOffset).navigate(focus)
    }
}
