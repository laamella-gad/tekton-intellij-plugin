package com.laamella.tekton.ide.graph

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiElement
import com.laamella.tekton.loader.PsiLoader
import org.jetbrains.yaml.YAMLTokenTypes
import org.jetbrains.yaml.psi.YAMLDocument
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping

/** "Show graph" gutter icon on the `kind:` key of a Pipeline or PipelineRun (design §8.1). */
class ShowGraphLineMarkerProvider : LineMarkerProvider {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.node.elementType != YAMLTokenTypes.SCALAR_KEY || element.text != "kind") return null
        val kv = element.parent as? YAMLKeyValue ?: return null
        val top = kv.parent as? YAMLMapping ?: return null
        val doc = top.parent as? YAMLDocument ?: return null
        val (_, kind) = PsiLoader.header(doc) ?: return null
        if (kind != "Pipeline" && kind != "PipelineRun") return null
        val name = PsiLoader.nameOf(doc) ?: return null
        val url = element.containingFile.virtualFile?.url ?: return null
        val target = GraphTarget(kind, name, url)
        return LineMarkerInfo(
            element, element.textRange, AllIcons.Actions.ShowAsTree,
            { "Show $kind '$name' in the Tekton graph" },
            { _, e ->
                val project = e.project ?: return@LineMarkerInfo
                val tw = ToolWindowManager.getInstance(project).getToolWindow("Tekton") ?: return@LineMarkerInfo
                tw.activate { TektonGraphPanel.of(project)?.show(target) }
            },
            GutterIconRenderer.Alignment.LEFT,
            { "Show Tekton graph" },
        )
    }
}
