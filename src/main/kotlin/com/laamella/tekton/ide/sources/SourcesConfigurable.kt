package com.laamella.tekton.ide.sources

import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.laamella.tekton.sources.Source
import com.laamella.tekton.sources.SourceType
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/** Settings | Tools | Tekton Task Sources: one tab per scope (design §9). */
class SourcesConfigurable(private val project: Project) : SearchableConfigurable {
    private val projectTab = ScopeTab(project)
    private val globalTab = ScopeTab(project)
    private val offline = JBCheckBox("Offline mode (never fetch; cached content is still used)")

    override fun getId() = "tekton.sources"
    override fun getDisplayName() = "Tekton Task Sources"

    override fun createComponent(): JComponent {
        val clear = JButton("Clear Cache").apply {
            addActionListener {
                TektonSources.clearCache()
                Messages.showInfoMessage(this, "Fetched Tekton tasks were deleted; they are fetched again when needed.", "Tekton Cache")
            }
        }
        val global = panel {
            row { cell(globalTab.component).align(AlignX.FILL).align(AlignY.FILL) }.resizableRow()
            row { cell(offline) }
            row { cell(clear); comment("Cache: ${TektonSources.cacheRoot()}") }
        }
        val tabs = JBTabbedPane()
        tabs.addTab("Project", projectTab.component)
        tabs.addTab("Global", global)
        return panel {
            row {
                comment("Where Tasks and Pipelines not found in the project come from. Project sources are tried first, then global ones, " +
                    "each in list order. Remote sources are only contacted for refs they match.")
            }
            row { cell(tabs).align(AlignX.FILL).align(AlignY.FILL) }.resizableRow()
        }
    }

    override fun isModified(): Boolean =
        projectTab.isModified(ProjectSourcesSettings.getInstance(project)) || globalTab.isModified(GlobalSourcesSettings.getInstance()) ||
            offline.isSelected != GlobalSourcesSettings.getInstance().offline

    override fun apply() {
        projectTab.apply(ProjectSourcesSettings.getInstance(project))
        globalTab.apply(GlobalSourcesSettings.getInstance())
        GlobalSourcesSettings.getInstance().offline = offline.isSelected
        TektonSources.refreshAll()
    }

    override fun reset() {
        projectTab.reset(ProjectSourcesSettings.getInstance(project))
        globalTab.reset(GlobalSourcesSettings.getInstance())
        offline.isSelected = GlobalSourcesSettings.getInstance().offline
    }

    /** Ordered source list with add/edit/remove/reorder, and ignore patterns one per line. */
    private class ScopeTab(private val project: Project) {
        private val model = DefaultListModel<Source>()
        private val list = JBList(model).apply { emptyText.text = "No task sources" }
        private val ignores = JBTextArea(4, 40)

        val component: JPanel = run {
            val decorated = ToolbarDecorator.createDecorator(list)
                .setAddAction { edit(null) }
                .setEditAction { edit(list.selectedIndex) }
                .createPanel()
            list.addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2 && list.selectedIndex >= 0) edit(list.selectedIndex) }
            })
            panel {
                row { cell(decorated).align(AlignX.FILL).align(AlignY.FILL) }.resizableRow()
                row { cell(JBLabel("Ignored refs (one pattern per line, e.g. cluster/* or task/my-task):")) }
                row { cell(JBScrollPane(ignores)).align(AlignX.FILL) }
            }.apply { border = JBUI.Borders.empty(6) }
        }

        private fun edit(index: Int?) {
            val initial = index?.let { model[it] } ?: Source(SourceType.DIR, "")
            val d = SourceDialog(project, initial, askScope = false, title = if (index == null) "Add Task Source" else "Edit Task Source")
            if (!d.showAndGet()) return
            if (index == null) model.addElement(d.source) else model.set(index, d.source)
        }

        private fun sources() = (0 until model.size()).map { model[it] }
        private fun patterns() = ignores.text.lines().map { it.trim() }.filter { it.isNotEmpty() }

        fun isModified(s: SourcesSettings) = sources() != s.sources || patterns() != s.ignores
        fun apply(s: SourcesSettings) = s.update(sources(), patterns())
        fun reset(s: SourcesSettings) {
            model.clear(); s.sources.forEach(model::addElement)
            ignores.text = s.ignores.joinToString("\n")
        }
    }
}
