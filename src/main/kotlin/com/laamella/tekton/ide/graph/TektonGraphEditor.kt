package com.laamella.tekton.ide.graph

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.*
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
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

/** The one in-memory file per project behind the "Tekton Graph" editor tab (design §8.1). */
class TektonGraphFile : LightVirtualFile("Tekton Graph", TektonGraphFileType, "") {
    init { isWritable = false }
}

/** Opens and finds the graph tab of a project. */
@Service(Service.Level.PROJECT)
class TektonGraphService(private val project: Project) {
    val file = TektonGraphFile()

    /** Opens (or focuses) the graph tab; then shows [target] in it, if given. */
    fun open(target: GraphTarget? = null) {
        val editors = FileEditorManager.getInstance(project).openFile(file, true)
        val panel = editors.filterIsInstance<TektonGraphEditor>().firstOrNull()?.panel ?: return
        if (target != null) panel.show(target)
    }

    /** The panel of the open graph tab, or null when the tab is closed. */
    fun panel(): TektonGraphPanel? =
        FileEditorManager.getInstance(project).getEditors(file).filterIsInstance<TektonGraphEditor>().firstOrNull()?.panel

    companion object {
        fun getInstance(project: Project): TektonGraphService = project.getService(TektonGraphService::class.java)
    }
}

class TektonGraphEditor(project: Project, private val file: VirtualFile) : UserDataHolderBase(), FileEditor {
    val panel = TektonGraphPanel(project).also { Disposer.register(this, it) }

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
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = TektonGraphEditor(project, file)
    override fun getEditorTypeId() = "tekton-graph"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** View | Tekton Graph: opens the graph tab. */
class ShowTektonGraphAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        TektonGraphService.getInstance(e.project ?: return).open()
    }
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = e.project != null }
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
