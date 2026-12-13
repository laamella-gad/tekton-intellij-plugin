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
import com.intellij.openapi.vfs.VfsUtilCore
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
import java.awt.event.HierarchyEvent
import javax.swing.JPanel

/** A Pipeline, PipelineRun or trigger kind ([TektonModel.TRIGGER_KINDS]) shown in a graph tab. */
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
    @Volatile var target: GraphTarget? = initial
        private set

    private val graph = GraphComponent(project)
    private val info = JBLabel(InfoText.HINT)
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    init {
        val settings = TektonViewSettings.getInstance(project)
        graph.setOptions(settings.options)
        graph.onSelectionChanged = { html -> info.text = "<html>$html</html>".replace("<html><html>", "<html>").replace("</html></html>", "</html>") }
        graph.onOffsetsChanged = { o -> graphKey?.let { TektonViewSettings.getInstance(project).setOffsets(it, o) } }

        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Reload the pipeline graph, rescan directory sources and refetch remote refs", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) {
                    TektonSources.getInstance(project).refresh()
                    rebuild(keepSelection = true)
                }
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
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            addSeparator()
            add(toggle("Pipeline Params", "Show the pipeline params source node", AllIcons.Nodes.Parameter, { it.pipelineParams }) { o, v -> o.copy(pipelineParams = v) })
            add(toggle("Pipeline Results", "Show the pipeline results sink node", AllIcons.General.Export, { it.pipelineResults }) { o, v -> o.copy(pipelineResults = v) })
            add(toggle("Workspaces", "Show workspace ports and the pipeline workspaces node", AllIcons.Nodes.Folder, { it.workspaces }) { o, v -> o.copy(workspaces = v) })
            add(toggle("Literal Values", "Show literal and default values next to ports", AllIcons.Debugger.Value, { it.literals }) { o, v -> o.copy(literals = v) })
            add(toggle("Collapse Nodes", "Show task headers only, one edge per task pair", AllIcons.Actions.Collapseall, { it.collapse }) { o, v -> o.copy(collapse = v) })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("TektonGraph", group, true)
        toolbar.targetComponent = graph

        val top = JPanel(BorderLayout())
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

    private fun toggle(text: String, description: String, icon: javax.swing.Icon, get: (ViewOptions) -> Boolean, set: (ViewOptions, Boolean) -> ViewOptions) =
        object : DumbAwareToggleAction(text, description, icon) {
            override fun update(e: AnActionEvent) {
                super.update(e)
                // The pipeline nodes (params, results, workspaces) are not in the trigger view; "Collapse Nodes" applies.
                e.presentation.isEnabled = target?.kind !in TektonModel.TRIGGER_KINDS || text == "Collapse Nodes"
            }
            override fun isSelected(e: AnActionEvent) = get(graph.options)
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                val o = set(graph.options, state)
                graph.setOptions(o)
                TektonViewSettings.getInstance(project).options = o
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }

    // ------------------------------------------------------------------ loading

    /** Key of the shown graph for stored node positions. */
    private var graphKey: String? = null

    private fun keyOf(target: GraphTarget): String = "${target.fileUrl}#${target.kind}/${target.name}"

    /** A node to select once the graph that has it is shown. */
    private var pendingNode: String? = null

    /** Selects node [id] now, or after the graph is built when it is not shown yet. */
    @com.intellij.util.concurrency.annotations.RequiresEdt
    fun selectNode(id: String) {
        if (graph.graph?.node(id) != null) graph.select(Selection.OfNode(id)) else pendingNode = id
    }

    private fun rebuild(keepSelection: Boolean) {
        val wanted = target
        ReadAction.nonBlocking<Pair<GraphTarget, PipelineGraph?>?> {
            val vf = follow ?: wanted?.let { VirtualFileManager.getInstance().findFileByUrl(it.fileUrl) } ?: return@nonBlocking null
            val file = PsiManager.getInstance(project).findFile(vf) as? YAMLFile ?: return@nonBlocking null
            val all = PsiLoader.load(file).map { it.resource }
            if (wanted != null && wanted.kind in TektonModel.TRIGGER_KINDS) {
                all.firstOrNull { it.kind == wanted.kind && it.name == wanted.name }?.let { return@nonBlocking wanted to TektonModel.triggerGraph(project, it, file) }
                if (follow == null) return@nonBlocking null
            }
            // A followed file shows its Pipelines, PipelineRuns and EventListeners (the kinds the split editor opens for).
            val pipelines = all.filter { it is Pipeline || it is PipelineRun || (follow != null && it is EventListener) }
            // a followed file keeps its pipeline while it exists, else falls back to the first one
            val r = pipelines.firstOrNull { wanted != null && it.kind == wanted.kind && it.name == wanted.name }
                ?: wanted?.takeIf { it.kind == "Pipeline" }?.let { w -> embeddedPipelines(pipelines).firstOrNull { it.name == w.name } }
                ?: (if (follow != null) pipelines.firstOrNull() else null)
                ?: return@nonBlocking null
            val shown = GraphTarget(r.kind, r.name, r.source.file)
            if (r is EventListener) return@nonBlocking shown to TektonModel.triggerGraph(project, r, file)
            shown to TektonModel.pipelineOf(project, r, file)?.let { TektonModel.graph(project, it, file) }
        }.inSmartMode(project).expireWith(this).finishOnUiThread(ModalityState.any()) { result ->
            val shown = result?.first
            // An editor opened for one resource keeps it while it is gone, so it comes back when the resource does.
            val lost = wanted?.takeIf { shown == null && follow == null }
            if (shown != wanted && lost == null) target = shown
            val key = shown?.let { keyOf(it) }
            graphKey = key
            graph.setGraph(result?.second, keepSelection && shown == wanted, key?.let { TektonViewSettings.getInstance(project).offsets(it) } ?: emptyMap(),
                lost?.let { "${it.kind} ${it.name} in ${VfsUtilCore.urlToPath(it.fileUrl).substringAfterLast('/')}" })
            if (!keepSelection || shown != wanted) info.text = "<html>${InfoText.HINT}</html>"
            pendingNode?.let { id -> if (result?.second?.node(id) != null) { pendingNode = null; graph.select(Selection.OfNode(id)) } }
        }.submit(AppExecutorUtil.getAppExecutorService())
    }


    /** Every `pipelineSpec` embedded in a pipeline task, at any depth; named after its pipeline task. */
    private fun embeddedPipelines(top: List<TektonResource>): List<Pipeline> {
        val out = ArrayList<Pipeline>()
        fun walk(p: Pipeline?) {
            p?.allTasks?.forEach { pt -> (pt.target as? TaskTarget.InlinePipeline)?.spec?.let { out += it; walk(it) } }
        }
        top.forEach { walk(it as? Pipeline ?: (it as? PipelineRun)?.pipelineSpec) }
        return out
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
     * Caret in a Task → select the nodes using it; caret in another Pipeline/PipelineRun/EventListener of the
     * followed file → show that one (design §8.1).
     */
    private fun followCaret(editor: Editor) {
        val vf = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        val offset = editor.caretModel.offset
        ReadAction.nonBlocking<TektonResource?> {
            val f = PsiManager.getInstance(project).findFile(vf) as? YAMLFile ?: return@nonBlocking null
            PsiLoader.load(f).firstOrNull { it.document.textRange.containsOffset(offset) }?.resource
        }.expireWith(this).finishOnUiThread(ModalityState.any()) { r ->
            if ((r is Pipeline || r is PipelineRun || r is EventListener) && vf == follow) {
                val t = GraphTarget(r.kind, r.name, r.source.file)
                if (t != target) {
                    target = t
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
