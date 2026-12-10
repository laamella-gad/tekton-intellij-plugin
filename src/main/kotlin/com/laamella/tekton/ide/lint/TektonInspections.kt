package com.laamella.tekton.ide.lint

import com.intellij.codeInspection.*
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.laamella.tekton.analysis.Finding
import com.laamella.tekton.analysis.Lint
import com.laamella.tekton.analysis.LintCategory
import com.laamella.tekton.analysis.LintContext
import com.laamella.tekton.analysis.Severity
import com.laamella.tekton.ide.PipelinesAsCode
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.ide.sources.AddSourceFix
import com.laamella.tekton.ide.sources.IgnoreRefFix
import com.laamella.tekton.ide.sources.TektonSources
import com.laamella.tekton.loader.PsiLoader
import org.jetbrains.yaml.psi.YAMLFile

/** Lint findings located in one file. Cached until any PSI changes, since refs cross files. */
object TektonLint {
    fun findings(file: YAMLFile): List<Finding> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(compute(file), PsiModificationTracker.MODIFICATION_COUNT, TektonSources.getInstance(file.project).tracker)
    }

    private fun compute(file: YAMLFile): List<Finding> {
        val resources = PsiLoader.load(file).map { it.resource }
        if (resources.isEmpty()) return emptyList()
        val url = file.virtualFile?.url ?: return emptyList()
        val ctx = LintContext(
            resolver = TektonModel.resolver(file.project, file),
            pipelineOf = { TektonModel.pipelineOf(file.project, it, file) },
            lenient = PipelinesAsCode.tektonDir(file.virtualFile) != null,
        )
        return Lint.check(resources, ctx).filter { it.source.file == url }
    }
}

/**
 * One inspection per [LintCategory] (design §7), so each can be toggled and re-leveled in the
 * inspection profile. Error findings follow the profile level; warnings and weak warnings keep
 * their own. The plugin never edits YAML: the only fixes are the task-source and ignore actions
 * on unresolved refs, which change plugin settings.
 */
abstract class TektonInspection(private val category: LintCategory) : LocalInspectionTool() {
    override fun checkFile(file: PsiFile, manager: InspectionManager, isOnTheFly: Boolean): Array<ProblemDescriptor>? {
        if (file !is YAMLFile) return null
        val text = file.viewProvider.contents
        return TektonLint.findings(file).filter { it.category == category }.mapNotNull { f ->
            val range = rangeOf(f, text) ?: return@mapNotNull null
            val start = file.findElementAt(range.startOffset) ?: return@mapNotNull null
            val end = file.findElementAt(range.endOffset - 1) ?: start
            val element = PsiTreeUtil.findCommonParent(start, end) ?: file
            val type = when (f.severity) {
                Severity.ERROR -> ProblemHighlightType.GENERIC_ERROR_OR_WARNING
                Severity.WARNING -> ProblemHighlightType.WARNING
                Severity.WEAK -> ProblemHighlightType.WEAK_WARNING
                Severity.INFO -> ProblemHighlightType.INFORMATION
            }
            manager.createProblemDescriptor(element, range.shiftLeft(element.textRange.startOffset),
                "[${f.ruleId.removePrefix("TKN-")}] ${f.message}", type, isOnTheFly, *fixes(f))
        }.toTypedArray()
    }

    private fun fixes(f: Finding): Array<LocalQuickFix> {
        val (ref, wantPipeline) = f.unresolved ?: return LocalQuickFix.EMPTY_ARRAY
        if ((ref as? com.laamella.tekton.model.Ref.Local)?.kind == "ClusterTask" || (ref as? com.laamella.tekton.model.Ref.Resolver)?.resolver == "http")
            return arrayOf(IgnoreRefFix(ref, wantPipeline))
        return arrayOf(AddSourceFix(ref, wantPipeline), IgnoreRefFix(ref, wantPipeline))
    }

    private fun rangeOf(f: Finding, text: CharSequence): TextRange? {
        val s = f.source.startOffset.coerceIn(0, text.length)
        val e = f.source.endOffset.coerceIn(s, text.length)
        if (f.refText != null) {
            val at = text.toString().indexOf(f.refText, s)
            if (at >= 0 && at + f.refText.length <= e) return TextRange(at, at + f.refText.length)
        }
        return if (e > s) TextRange(s, e) else null
    }
}

class TektonReferencesInspection : TektonInspection(LintCategory.REFERENCES)
class TektonParamsWorkspacesInspection : TektonInspection(LintCategory.PARAMS_WORKSPACES)
class TektonPipelineStructureInspection : TektonInspection(LintCategory.STRUCTURE)
class TektonDeprecatedApiInspection : TektonInspection(LintCategory.DEPRECATED)
class TektonVariableSyntaxInspection : TektonInspection(LintCategory.SYNTAX)
class TektonBestPracticesInspection : TektonInspection(LintCategory.BEST_PRACTICES)
class TektonStrictBestPracticesInspection : TektonInspection(LintCategory.BEST_PRACTICES_STRICT)
