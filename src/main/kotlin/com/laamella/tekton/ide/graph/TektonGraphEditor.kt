package com.laamella.tekton.ide.graph

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.*
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.annotations.RequiresReadLock
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.Pipeline
import com.laamella.tekton.model.PipelineRun
import java.beans.PropertyChangeListener
import javax.swing.Icon
import javax.swing.JComponent

/** File type of the graph tab; only used by [TektonGraphFile], never registered for real files. */
object TektonGraphFileType : FileType {
    override fun getName() = "Tekton Graph"
    override fun getDescription() = "Tekton pipeline graph"
    override fun getDefaultExtension() = ""
    override fun getIcon(): Icon = IconLoader.getIcon("/icons/tekton.svg", TektonGraphFileType::class.java)
    override fun isBinary() = true
    override fun isReadOnly() = true
}

/**
 * The in-memory file behind the graph tab of one [target]. The tab is named after the pipeline, plus
 * the differing folders when the project has same-named ones, e.g. `p · 0.2` (design §8.1).
 */
class TektonGraphFile(
    val target: GraphTarget,
    title: String = target.name,
    /** The pipeline's `spec.displayName`, shown in the tab's tooltip. */
    val displayName: String? = null,
) : LightVirtualFile(title, TektonGraphFileType, "") {
    init { isWritable = false }
}

/** Tooltip of a graph tab: kind, name and the file it comes from, since tabs of same-named pipelines look alike. */
class TektonGraphTabTitleProvider : EditorTabTitleProvider, DumbAware {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? = (file as? TektonGraphFile)?.name

    override fun getEditorTabTooltipText(project: Project, file: VirtualFile): String? {
        val t = (file as? TektonGraphFile)?.target ?: return null
        val path = VirtualFileManager.getInstance().findFileByUrl(t.fileUrl)?.presentableUrl ?: t.fileUrl
        val shown = (file as TektonGraphFile).displayName?.let { " ($it)" } ?: ""
        return "${t.kind} ${t.name}$shown in $path"
    }
}

/** Opens graph tabs: one per Pipeline or PipelineRun. */
@Service(Service.Level.PROJECT)
class TektonGraphService(private val project: Project) {
    private val files = HashMap<GraphTarget, TektonGraphFile>()

    /** Opens the tab of [target], or focuses it when it is already open. */
    fun open(target: GraphTarget) {
        files[target]?.let { FileEditorManager.getInstance(project).openFile(it, true); return }
        ReadAction.nonBlocking<Pair<String, String?>> { titleOf(target) to displayNameOf(target) }
            .inSmartMode(project).expireWith(project)
            .finishOnUiThread(ModalityState.nonModal()) { (title, displayName) ->
                FileEditorManager.getInstance(project).openFile(files.getOrPut(target) { TektonGraphFile(target, title, displayName) }, true)
            }.submit(AppExecutorUtil.getAppExecutorService())
    }

    /** Tab title of [target]: its name, plus what tells it apart from same-named pipelines ([GraphTarget.disambiguate]). */
    @RequiresReadLock
    fun titleOf(target: GraphTarget): String {
        val same = TektonResourceIndex.all(project, setOf(target.kind)).map { it.resource }.filter { it.name == target.name }
            .map { GraphTarget(it.kind, it.name, it.source.file) }
        val labelled = GraphTarget.disambiguate((same + target).distinct()).first { it == target }
        return if (labelled.detail.isEmpty()) target.name else "${target.name} · ${labelled.detail}"
    }

    /** `spec.displayName` of the pipeline [target] shows: the Pipeline's, or the PipelineRun's inline `pipelineSpec`'s. */
    @RequiresReadLock
    fun displayNameOf(target: GraphTarget): String? =
        when (val r = TektonResourceIndex.all(project, setOf(target.kind)).map { it.resource }
            .firstOrNull { it.name == target.name && it.source.file == target.fileUrl }) {
            is Pipeline -> r.displayName
            is PipelineRun -> r.pipelineSpec?.displayName
            else -> null
        }

    companion object {
        fun getInstance(project: Project): TektonGraphService = project.getService(TektonGraphService::class.java)
    }
}

class TektonGraphEditor(project: Project, private val file: TektonGraphFile) : UserDataHolderBase(), FileEditor {
    val panel = TektonGraphPanel(project, file.target).also { Disposer.register(this, it) }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel
    override fun getName() = "Graph"
    override fun getFile() = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}

class TektonGraphEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is TektonGraphFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = TektonGraphEditor(project, file as TektonGraphFile)
    override fun getEditorTypeId() = "tekton-graph"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}
