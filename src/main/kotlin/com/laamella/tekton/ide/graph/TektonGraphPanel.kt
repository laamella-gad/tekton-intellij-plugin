package com.laamella.tekton.ide.graph

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.*
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.laamella.tekton.analysis.PipelineGraph
import com.laamella.tekton.analysis.TaskNode
import com.laamella.tekton.analysis.ViewOptions
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.ide.sources.TektonSources
import com.laamella.tekton.ide.sources.TektonSourcesListener
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JPanel

/** An entry in the pipeline selector. */
data class GraphTarget(val kind: String, val name: String, val fileUrl: String) {
    /** Tells same-named entries apart (the differing part of their paths); not part of equality. */
    var detail: String = ""

    override fun toString() = "$name ($kind)" + if (detail.isEmpty()) "" else " · $detail"

    companion object {
        /**
         * Sets [detail] on entries that share kind and name: the folders in which their paths differ
         * (e.g. `0.2` for `task/x/0.2/tests/p.yaml`), or the file name when the folders are equal.
         */
        fun disambiguate(targets: List<GraphTarget>): List<GraphTarget> {
            targets.groupBy { it.kind to it.name }.values.filter { it.size > 1 }.forEach { same ->
                val dirs = same.map { it.fileUrl.substringAfter("://").split('/').dropLast(1) }
                val lead = generateSequence(0) { it + 1 }.takeWhile { i -> dirs.all { it.size > i } && dirs.all { it[i] == dirs[0][i] } }.count()
                val trail = generateSequence(0) { it + 1 }.takeWhile { i -> dirs.all { it.size - i > lead } && dirs.all { it[it.size - 1 - i] == dirs[0][dirs[0].size - 1 - i] } }.count()
                same.forEachIndexed { k, t ->
                    val d = dirs[k]
                    t.detail = d.subList(lead, d.size - trail).joinToString("/").ifEmpty { t.fileUrl.substringAfterLast('/') }
                }
            }
            return targets
        }
    }
}

/** Content of the "Tekton Graph" editor tab (design §8.1). */
class TektonGraphPanel(private val project: Project) : SimpleToolWindowPanel(false, true), Disposable {
    private val graph = GraphComponent(project)
    private val combo = ComboBox<GraphTarget>()
    private val info = JBLabel(InfoText.HINT)
    private val crumb = JBLabel()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private var updatingCombo = false

    /** Pipelines-in-Pipelines drill-down: parent graphs, innermost last. */
    private val stack = ArrayList<Pair<String, Pipeline>>()
    private var drilled: Pipeline? = null

    init {
        val settings = TektonViewSettings.getInstance(project)
        graph.setOptions(settings.options)
        graph.onSelectionChanged = { html -> info.text = "<html>$html</html>".replace("<html><html>", "<html>").replace("</html></html>", "</html>") }
        graph.onDrillDown = { n -> drillDown(n) }
        graph.onOffsetsChanged = { o -> graphKey?.let { TektonViewSettings.getInstance(project).setOffsets(it, o) } }

        combo.renderer = SimpleListCellRenderer.create("") { it?.toString() ?: "" }
        combo.addActionListener {
            if (!updatingCombo) {
                stack.clear(); drilled = null; crumb.text = ""
                rebuild(keepSelection = false)
            }
        }

        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Reload the pipeline graph, rescan directory sources and refetch remote refs", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) {
                    TektonSources.getInstance(project).refresh()
                    reloadTargets()
                }
            })
            add(object : DumbAwareAction("Back", "Back to the parent pipeline", AllIcons.Actions.Back) {
                override fun actionPerformed(e: AnActionEvent) = drillUp()
                override fun update(e: AnActionEvent) { e.presentation.isEnabled = stack.isNotEmpty() }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            addSeparator()
            add(object : DumbAwareAction("Zoom Out", null, AllIcons.General.ZoomOut) {
                override fun actionPerformed(e: AnActionEvent) = graph.setZoom(graph.zoom / 1.2)
            })
            add(object : DumbAwareAction("Zoom In", null, AllIcons.General.ZoomIn) {
                override fun actionPerformed(e: AnActionEvent) = graph.setZoom(graph.zoom * 1.2)
            })
            add(object : DumbAwareAction("Fit", "Fit the graph into the window", AllIcons.General.FitContent) {
                override fun actionPerformed(e: AnActionEvent) = graph.fit()
            })
            add(object : DumbAwareAction("Actual Size", null, AllIcons.General.ActualZoom) {
                override fun actionPerformed(e: AnActionEvent) = graph.setZoom(1.0)
            })
            add(object : DumbAwareAction("Reset Layout", "Undo all node moves in this graph", AllIcons.Actions.Rollback) {
                override fun actionPerformed(e: AnActionEvent) {
                    graph.setOffsets(emptyMap())
                    graphKey?.let { TektonViewSettings.getInstance(project).setOffsets(it, emptyMap()) }
                }
                override fun update(e: AnActionEvent) { e.presentation.isEnabled = graph.offsets.isNotEmpty() }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            addSeparator()
            add(toggle("Pipeline Params", "Show the pipeline params source node", { it.pipelineParams }) { o, v -> o.copy(pipelineParams = v) })
            add(toggle("Pipeline Results", "Show the pipeline results sink node", { it.pipelineResults }) { o, v -> o.copy(pipelineResults = v) })
            add(toggle("Workspaces", "Show workspace ports and the pipeline workspaces node", { it.workspaces }) { o, v -> o.copy(workspaces = v) })
            add(toggle("Literal Values", "Show literal and default values next to ports", { it.literals }) { o, v -> o.copy(literals = v) })
            add(toggle("Collapse Nodes", "Show task headers only, one edge per task pair", { it.collapse }) { o, v -> o.copy(collapse = v) })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("TektonGraph", group, true)
        toolbar.targetComponent = graph

        val top = JPanel(BorderLayout())
        val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
        left.add(combo)
        left.add(crumb)
        top.add(left, BorderLayout.WEST)
        top.add(toolbar.component, BorderLayout.CENTER)

        info.border = JBUI.Borders.empty(6, 10)
        info.foreground = JBColor.foreground()
        val bottom = JPanel(BorderLayout())
        bottom.border = JBUI.Borders.customLineTop(JBColor.border())
        bottom.add(info, BorderLayout.CENTER)

        val content = JPanel(BorderLayout())
        content.add(top, BorderLayout.NORTH)
        content.add(JBScrollPane(graph).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        content.add(bottom, BorderLayout.SOUTH)
        setContent(content)

        installListeners()
        reloadTargets()
    }

    private fun toggle(text: String, description: String, get: (ViewOptions) -> Boolean, set: (ViewOptions, Boolean) -> ViewOptions) =
        object : DumbAwareToggleAction(text, description, null) {
            override fun isSelected(e: AnActionEvent) = get(graph.options)
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                val o = set(graph.options, state)
                graph.setOptions(o)
                TektonViewSettings.getInstance(project).options = o
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }

    // ------------------------------------------------------------------ loading

    /** Reloads the selector from the project index, then rebuilds the graph. */
    fun reloadTargets(select: GraphTarget? = null) {
        ReadAction.nonBlocking<List<GraphTarget>> {
            GraphTarget.disambiguate(TektonResourceIndex.all(project, setOf("Pipeline", "PipelineRun")).map {
                GraphTarget(it.resource.kind, it.resource.name, it.resource.source.file)
            })
        }.inSmartMode(project).expireWith(this).finishOnUiThread(ModalityState.any()) { targets ->
            val wanted = select ?: combo.selectedItem as? GraphTarget
            updatingCombo = true
            combo.removeAllItems()
            targets.forEach { combo.addItem(it) }
            combo.selectedItem = targets.firstOrNull { it == wanted } ?: targets.firstOrNull()
            updatingCombo = false
            rebuild(keepSelection = wanted != null && wanted == combo.selectedItem)
        }.submit(AppExecutorUtil.getAppExecutorService())
    }

    /** Selects [target] (adding it if the index has not caught up) and shows its graph. */
    fun show(target: GraphTarget) {
        updatingCombo = true
        val items = (0 until combo.itemCount).map { combo.getItemAt(it) }
        if (items.none { it == target }) {
            combo.removeAllItems()
            GraphTarget.disambiguate(items + target).forEach { combo.addItem(it) }
        }
        stack.clear(); drilled = null; crumb.text = ""
        // select the labelled instance in the combo, not the caller's copy (equal, but without detail)
        combo.selectedItem = (0 until combo.itemCount).map { combo.getItemAt(it) }.first { it == target }
        updatingCombo = false
        rebuild(keepSelection = false)
    }

    /** Key of the shown graph for stored node positions: the selected resource plus the drill-down path. */
    private var graphKey: String? = null

    private fun keyOf(target: GraphTarget?, inner: Pipeline?): String? =
        target?.let { t -> "${t.fileUrl}#${t.kind}/${t.name}" + (if (inner == null) "" else (stack.map { it.first } + inner.name).joinToString(">", ">")) }

    private fun rebuild(keepSelection: Boolean) {
        val target = combo.selectedItem as? GraphTarget
        val inner = drilled
        val key = keyOf(target, inner)
        ReadAction.nonBlocking<PipelineGraph?> {
            if (target == null) return@nonBlocking null
            val file = VirtualFileManager.getInstance().findFileByUrl(target.fileUrl)?.let { PsiManager.getInstance(project).findFile(it) } as? YAMLFile
                ?: return@nonBlocking null
            if (inner != null) return@nonBlocking TektonModel.graph(project, inner, file)
            val r = PsiLoader.load(file).map { it.resource }.firstOrNull { it.kind == target.kind && it.name == target.name }
                ?: return@nonBlocking null
            TektonModel.pipelineOf(project, r, file)?.let { TektonModel.graph(project, it, file) }
        }.inSmartMode(project).expireWith(this).finishOnUiThread(ModalityState.any()) { g ->
            graphKey = key
            graph.setGraph(g, keepSelection, key?.let { TektonViewSettings.getInstance(project).offsets(it) } ?: emptyMap())
            if (!keepSelection) info.text = "<html>${InfoText.HINT}</html>"
        }.submit(AppExecutorUtil.getAppExecutorService())
    }

    // ------------------------------------------------------------------ Pipelines-in-Pipelines

    private fun drillDown(n: com.laamella.tekton.analysis.Node) {
        val t = n as? TaskNode ?: return
        val child = t.resolved as? Pipeline ?: return
        val current = graph.graph?.pipeline ?: return
        if (stack.any { it.second.name == child.name } || current.name == child.name) return // cycle
        stack += t.title to current
        drilled = child
        crumb.text = (stack.map { it.second.name } + child.name).joinToString(" › ")
        rebuild(keepSelection = false)
    }

    private fun drillUp() {
        if (stack.isEmpty()) return
        val (_, parent) = stack.removeAt(stack.size - 1)
        drilled = if (stack.isEmpty()) null else parent
        crumb.text = if (stack.isEmpty()) "" else (stack.map { it.second.name } + parent.name).joinToString(" › ")
        rebuild(keepSelection = false)
    }

    // ------------------------------------------------------------------ following the editor

    private fun installListeners() {
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childrenChanged(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childAdded(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childRemoved(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childReplaced(event: PsiTreeChangeEvent) = changed(event.file)
            private fun changed(f: PsiFile?) {
                if (f != null && f !is YAMLFile) return
                alarm.cancelAllRequests()
                alarm.addRequest({ ApplicationManager.getApplication().invokeLater({ reloadTargets() }, ModalityState.any()) }, 500)
            }
        }, this)

        project.messageBus.connect(this).subscribe(TektonSourcesListener.TOPIC, TektonSourcesListener { rebuild(keepSelection = true) })
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) = followCaret()
        })
        EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) {
                if (event.editor.project == project) followCaret()
            }
        }, this)
    }

    private var lastFollowed: Pair<String, Int>? = null

    /** Caret in a Pipeline/PipelineRun → show it; caret in a Task → select the nodes using it (design §8.1). */
    private fun followCaret() {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
        val vf = FileEditorManager.getInstance(project).selectedFiles.firstOrNull() ?: return
        val offset = editor.caretModel.offset
        ReadAction.nonBlocking<TektonResource?> {
            val f = PsiManager.getInstance(project).findFile(vf) as? YAMLFile ?: return@nonBlocking null
            PsiLoader.load(f).firstOrNull { it.document.textRange.containsOffset(offset) }?.resource
        }.expireWith(this).finishOnUiThread(ModalityState.any()) { r ->
            if (r == null) return@finishOnUiThread
            val key = r.source.file + "#" + r.name to r.source.startOffset
            when (r) {
                is Pipeline, is PipelineRun -> {
                    if (lastFollowed == key) return@finishOnUiThread
                    lastFollowed = key
                    val t = GraphTarget(r.kind, r.name, r.source.file)
                    if (combo.selectedItem != t || drilled != null) show(t)
                }
                is Task -> {
                    val node = graph.graph?.taskNodes?.firstOrNull { (it.resolved as? Task)?.name == r.name }
                    if (node != null && graph.selection?.node != node.id) graph.select(Selection.OfNode(node.id))
                }
                else -> {}
            }
        }.submit(AppExecutorUtil.getAppExecutorService())
    }

    override fun dispose() {}

    companion object {
        fun of(project: Project): TektonGraphPanel? = TektonGraphService.getInstance(project).panel()
    }
}
