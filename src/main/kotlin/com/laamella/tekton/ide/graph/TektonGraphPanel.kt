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
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.*
import com.intellij.ui.JBColor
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
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.YAMLFile
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.HierarchyEvent
import javax.swing.JPanel

/** A Pipeline or PipelineRun shown in a graph tab. */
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

/**
 * The graph view (design §8.1). In a graph tab it shows one fixed Pipeline or PipelineRun ([initial]).
 * As the preview of a split editor ([follow] set) it shows the pipeline of that file under the caret,
 * or else the file's first one.
 */
class TektonGraphPanel(
    private val project: Project,
    initial: GraphTarget?,
    private val follow: VirtualFile? = null,
) : SimpleToolWindowPanel(false, true), Disposable {
    /** The shown Pipeline or PipelineRun; null while a followed file has none. */
    var target: GraphTarget? = initial
        private set

    private val graph = GraphComponent(project)
    private val info = JBLabel(InfoText.HINT)
    private val crumb = JBLabel()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    /** Pipelines-in-Pipelines drill-down: parent graphs, innermost last. */
    private val stack = ArrayList<Pair<String, Pipeline>>()
    private var drilled: Pipeline? = null

    init {
        val settings = TektonViewSettings.getInstance(project)
        graph.setOptions(settings.options)
        graph.onSelectionChanged = { html -> info.text = "<html>$html</html>".replace("<html><html>", "<html>").replace("</html></html>", "</html>") }
        graph.onDrillDown = { n -> drillDown(n) }
        graph.onOffsetsChanged = { o -> graphKey?.let { TektonViewSettings.getInstance(project).setOffsets(it, o) } }

        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Reload the pipeline graph, rescan directory sources and refetch remote refs", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) {
                    TektonSources.getInstance(project).refresh()
                    rebuild(keepSelection = true)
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
        rebuild(keepSelection = false)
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

    /** Key of the shown graph for stored node positions: the selected resource plus the drill-down path. */
    private var graphKey: String? = null

    private fun keyOf(target: GraphTarget, inner: Pipeline?): String =
        "${target.fileUrl}#${target.kind}/${target.name}" + (if (inner == null) "" else (stack.map { it.first } + inner.name).joinToString(">", ">"))

    private fun rebuild(keepSelection: Boolean) {
        val inner = drilled
        val wanted = target
        ReadAction.nonBlocking<Pair<GraphTarget, PipelineGraph?>?> {
            val vf = follow ?: wanted?.let { VirtualFileManager.getInstance().findFileByUrl(it.fileUrl) } ?: return@nonBlocking null
            val file = PsiManager.getInstance(project).findFile(vf) as? YAMLFile ?: return@nonBlocking null
            val pipelines = PsiLoader.load(file).map { it.resource }.filter { it is Pipeline || it is PipelineRun }
            // a followed file keeps its pipeline while it exists, else falls back to the first one
            val r = pipelines.firstOrNull { wanted != null && it.kind == wanted.kind && it.name == wanted.name }
                ?: (if (follow != null) pipelines.firstOrNull() else null)
                ?: return@nonBlocking null
            val shown = GraphTarget(r.kind, r.name, r.source.file)
            if (inner != null && shown == wanted) return@nonBlocking shown to TektonModel.graph(project, inner, file)
            shown to TektonModel.pipelineOf(project, r, file)?.let { TektonModel.graph(project, it, file) }
        }.inSmartMode(project).expireWith(this).finishOnUiThread(ModalityState.any()) { result ->
            val shown = result?.first
            if (shown != wanted) { target = shown; stack.clear(); drilled = null; crumb.text = "" }
            val key = shown?.let { keyOf(it, drilled) }
            graphKey = key
            graph.setGraph(result?.second, keepSelection && shown == wanted, key?.let { TektonViewSettings.getInstance(project).offsets(it) } ?: emptyMap())
            if (!keepSelection || shown != wanted) info.text = "<html>${InfoText.HINT}</html>"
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
                alarm.addRequest({ ApplicationManager.getApplication().invokeLater({ changed() }, ModalityState.any()) }, 500)
            }
        }, this)

        project.messageBus.connect(this).subscribe(TektonSourcesListener.TOPIC, TektonSourcesListener { changed() })
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && stale) changed()
        }
        EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) {
                if (event.editor.project == project) followCaret(event.editor)
            }
        }, this)
    }

    /** Set when the YAML or the sources changed while the graph was hidden (a background tab, a text-only split editor). */
    private var stale = false

    /** Rebuilds after a change, or postpones it until the graph is shown, so hidden graphs cost nothing. */
    private fun changed() {
        stale = !isShowing
        if (!stale) rebuild(keepSelection = true)
    }

    /**
     * Caret in a Task → select the nodes using it; caret in another Pipeline/PipelineRun of the
     * followed file → show that one (design §8.1).
     */
    private fun followCaret(editor: Editor) {
        val vf = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        val offset = editor.caretModel.offset
        ReadAction.nonBlocking<TektonResource?> {
            val f = PsiManager.getInstance(project).findFile(vf) as? YAMLFile ?: return@nonBlocking null
            PsiLoader.load(f).firstOrNull { it.document.textRange.containsOffset(offset) }?.resource
        }.expireWith(this).finishOnUiThread(ModalityState.any()) { r ->
            if ((r is Pipeline || r is PipelineRun) && vf == follow) {
                val t = GraphTarget(r.kind, r.name, r.source.file)
                if (t != target) {
                    target = t; stack.clear(); drilled = null; crumb.text = ""
                    if (isShowing) rebuild(keepSelection = false) else stale = true
                }
                return@finishOnUiThread
            }
            if (r !is Task) return@finishOnUiThread
            val node = graph.graph?.taskNodes?.firstOrNull { (it.resolved as? Task)?.name == r.name }
            if (node != null && graph.selection?.node != node.id) graph.select(Selection.OfNode(node.id))
        }.submit(AppExecutorUtil.getAppExecutorService())
    }

    override fun dispose() {}
}
