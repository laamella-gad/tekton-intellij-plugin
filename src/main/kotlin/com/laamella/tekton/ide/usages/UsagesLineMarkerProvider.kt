package com.laamella.tekton.ide.usages

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.concurrency.AppExecutorUtil
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.ide.graph.TektonGraphService
import com.laamella.tekton.loader.PsiLoader
import org.jetbrains.yaml.YAMLTokenTypes
import org.jetbrains.yaml.psi.YAMLDocument
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping
import java.awt.event.InputEvent
import java.awt.event.MouseEvent

/**
 * "Used by" gutter icon on the `kind:` key of a Task, ClusterTask or StepAction (design §8.5). The users
 * are found on click, not while highlighting, since that searches the whole project. A click on a user
 * goes to its ref in the YAML; Alt+click (or Alt+Enter) opens its pipeline graph with the task selected.
 */
class UsagesLineMarkerProvider : LineMarkerProvider {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.node.elementType != YAMLTokenTypes.SCALAR_KEY || element.text != "kind") return null
        val kv = element.parent as? YAMLKeyValue ?: return null
        val top = kv.parent as? YAMLMapping ?: return null
        val doc = top.parent as? YAMLDocument ?: return null
        val (_, kind) = PsiLoader.header(doc) ?: return null
        if (kind !in TektonUsages.KINDS) return null
        val name = PsiLoader.nameOf(doc) ?: return null
        val pointer = SmartPointerManager.createPointer(doc)
        return LineMarkerInfo(
            element, element.textRange, AllIcons.Actions.Find,
            { "Show where $kind '$name' is used" },
            { e, _ -> e.component?.let { showUsages(element.project, pointer, e, "$kind '$name'") } },
            GutterIconRenderer.Alignment.RIGHT,
            { "Show Tekton usages" },
        )
    }

    private fun showUsages(project: Project, pointer: com.intellij.psi.SmartPsiElementPointer<YAMLDocument>, e: MouseEvent, what: String) {
        val at = RelativePoint(e)
        ReadAction.nonBlocking<List<Usage>?> {
            val doc = pointer.element ?: return@nonBlocking null
            val file = doc.containingFile as? YAMLFile ?: return@nonBlocking null
            val target = PsiLoader.load(file).firstOrNull { it.document == doc }?.resource ?: return@nonBlocking null
            TektonUsages.of(project, target)
        }.inSmartMode(project).expireWith(project).finishOnUiThread(ModalityState.nonModal()) { usages ->
            if (usages.isNullOrEmpty()) {
                JBPopupFactory.getInstance().createMessage("$what is not used in the project").show(at)
                return@finishOnUiThread
            }
            JBPopupFactory.getInstance().createPopupChooserBuilder(usages.sortedBy { it.label })
                .setTitle("$what is used by")
                .setRenderer(textListCellRenderer { u -> u?.let { it.label + if (it.graph != null) "  (Alt: graph)" else "" } })
                .setAdText("Alt+click or Alt+Enter: show in the pipeline graph")
                .setItemChosenCallback { u ->
                    val alt = (IdeEventQueue.getInstance().trueCurrentEvent as? InputEvent)?.isAltDown == true
                    if (alt && u.graph != null) TektonGraphService.getInstance(project).open(u.graph, u.node)
                    else TektonModel.navigate(project, u.at)
                }
                .createPopup().show(at)
        }.submit(AppExecutorUtil.getAppExecutorService())
    }
}
