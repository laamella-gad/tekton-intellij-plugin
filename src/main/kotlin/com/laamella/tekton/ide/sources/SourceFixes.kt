package com.laamella.tekton.ide.sources

import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.laamella.tekton.model.Ref

/**
 * Alt+Enter actions on an unresolved ref (design §6.3). They change plugin settings only, never
 * the YAML, so they run outside a write action and have no preview.
 */
abstract class SettingsFix : LocalQuickFix {
    override fun startInWriteAction() = false
    override fun generatePreview(project: Project, previewDescriptor: ProblemDescriptor) = IntentionPreviewInfo.EMPTY
}

class AddSourceFix(private val ref: Ref, private val wantPipeline: Boolean) : SettingsFix() {
    override fun getFamilyName() = "Add Tekton task source…"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val file = descriptor.psiElement?.containingFile?.virtualFile
        ApplicationManager.getApplication().invokeLater {
            val d = SourceDialog(project, SourceDialog.prefill(ref, wantPipeline), askScope = true, title = "Add Tekton Task Source")
            if (!d.showAndGet()) return@invokeLater
            if (d.global) GlobalSourcesSettings.getInstance().add(d.source) else ProjectSourcesSettings.getInstance(project).add(d.source)
            SourceFeedback.getInstance(project).follow(ref, wantPipeline, file)
            if (d.global) TektonSources.refreshAll() else TektonSources.getInstance(project).refresh()
        }
    }
}

class IgnoreRefFix(private val ref: Ref, private val wantPipeline: Boolean) : SettingsFix() {
    override fun getFamilyName() = "Ignore unresolved Tekton ref…"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        ApplicationManager.getApplication().invokeLater {
            val d = IgnoreDialog(project, IgnoreDialog.patterns(ref, wantPipeline))
            if (!d.showAndGet() || d.value.isEmpty()) return@invokeLater
            if (d.global) GlobalSourcesSettings.getInstance().ignore(d.value) else ProjectSourcesSettings.getInstance(project).ignore(d.value)
            if (d.global) TektonSources.refreshAll() else TektonSources.getInstance(project).refresh()
        }
    }
}
