package com.laamella.tekton.ide.lint

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.*

/**
 * Ctrl+Click on `taskRef.name` / `pipelineRef.name`, `runAfter` entries and `$(params.x)`,
 * `$(tasks.t.results.r)`, `$(workspaces.w...)` (design §8.2). Navigation only: no PsiReference,
 * so nothing can be renamed through it.
 */
class TektonGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(source: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
        val file = source?.containingFile as? YAMLFile ?: return null
        val scalar = PsiTreeUtil.getParentOfType(source, YAMLScalar::class.java, false) ?: return null
        val target = TektonNavigation.target(file, scalar, offset) ?: return null
        return psiAt(file, target)?.let { arrayOf(it) }
    }

    private fun psiAt(context: YAMLFile, src: SourceRef): PsiElement? {
        val vf = VirtualFileManager.getInstance().findFileByUrl(src.file) ?: return null
        val f = if (vf == context.virtualFile) context else PsiManager.getInstance(context.project).findFile(vf) ?: return null
        val leaf = f.findElementAt(src.startOffset) ?: return null
        return PsiTreeUtil.getParentOfType(leaf, YAMLScalar::class.java, false) ?: leaf
    }
}

object TektonNavigation {
    /** Where Ctrl+Click at [offset] inside [scalar] goes, or null. Read action required. */
    fun target(file: YAMLFile, scalar: YAMLScalar, offset: Int): SourceRef? {
        val resources = PsiLoader.load(file).map { it.resource }
        if (resources.isEmpty()) return null
        val resolver = TektonModel.resolver(file.project, file)
        val kv = scalar.parent as? YAMLKeyValue
        if (kv != null && kv.keyText == "name") {
            val refMap = kv.parent as? YAMLMapping
            val refKey = (refMap?.parent as? YAMLKeyValue)?.keyText
            if (refKey == "taskRef" || refKey == "pipelineRef") {
                if (refMap.getKeyValueByKey("resolver") != null) return null
                fun str(k: String) = (refMap.getKeyValueByKey(k)?.value as? YAMLScalar)?.textValue
                val ref = Ref.Local(scalar.textValue, str("kind"), SourceRef.NONE, str("version"))
                return resolver.resolve(ref, refKey == "pipelineRef")?.nameSource
            }
        }
        val pipeline = enclosingPipeline(resources, offset)
        val seq = (scalar.parent as? YAMLSequenceItem)?.parent as? YAMLSequence
        if (pipeline != null && (seq?.parent as? YAMLKeyValue)?.keyText == "runAfter")
            return pipeline.allTasks.firstOrNull { it.name == scalar.textValue }?.nameSource

        val rel = offset - scalar.textRange.startOffset
        val ref = VarRefs.find(scalar.text).firstOrNull { rel >= it.start && rel < it.end } ?: return null
        val inline = pipeline?.allTasks?.mapNotNull { (it.target as? TaskTarget.InlineTask)?.spec }
            ?.firstOrNull { offset in it.source.startOffset until it.source.endOffset }
        val task = inline ?: resources.filterIsInstance<Task>().firstOrNull { offset in it.source.startOffset until it.source.endOffset }
        return when (ref) {
            is VarRef.Param -> task?.params?.firstOrNull { it.name == ref.name }?.nameSource
                ?: pipeline?.params?.firstOrNull { it.name == ref.name && !it.implicit }?.nameSource
            is VarRef.Workspace -> task?.workspaces?.firstOrNull { it.name == ref.name }?.nameSource
                ?: pipeline?.workspaces?.firstOrNull { it.name == ref.name }?.nameSource
            is VarRef.TaskResult -> {
                val pt = pipeline?.allTasks?.firstOrNull { it.name == ref.task } ?: return null
                val t = when (val tg = pt.target) {
                    is TaskTarget.InlineTask -> tg.spec
                    is TaskTarget.TaskByRef -> (tg.ref as? Ref.Local)?.let { resolver.resolve(it, false) } as? Task
                    else -> null
                }
                t?.results?.firstOrNull { it.name == ref.result }?.nameSource ?: pt.nameSource
            }
            is VarRef.TaskStatus -> ref.task?.let { n -> pipeline?.allTasks?.firstOrNull { it.name == n }?.nameSource }
            else -> null
        }
    }

    private fun enclosingPipeline(resources: List<TektonResource>, offset: Int): Pipeline? =
        resources.mapNotNull { r ->
            when (r) {
                is Pipeline -> r
                is PipelineRun -> r.pipelineSpec
                else -> null
            }
        }.firstOrNull { offset in it.source.startOffset until it.source.endOffset }
}
