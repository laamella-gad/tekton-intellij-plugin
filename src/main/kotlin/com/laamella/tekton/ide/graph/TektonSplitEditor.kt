package com.laamella.tekton.ide.graph

import com.intellij.openapi.fileEditor.*
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.pom.Navigatable
import com.intellij.util.ui.UIUtil
import org.jetbrains.yaml.YAMLFileType
import java.beans.PropertyChangeListener
import javax.swing.JComponent

/**
 * Split editor for YAML files with a Pipeline, PipelineRun or EventListener: text, text + graph, or graph, like
 * Markdown (design §8.1). Opens text-only; the IDE remembers the layout per file.
 */
class TektonSplitEditorProvider : TextEditorWithPreviewProvider(TektonGraphPreviewProvider()) {
    override fun createSplitEditor(firstEditor: TextEditor, secondEditor: FileEditor): FileEditor =
        TektonSplitEditor(firstEditor, secondEditor)
}

/**
 * Text + graph editor. Navigating to the YAML (double-click in the graph, Go to ...) moves the caret in
 * the text editor, which [TextEditorWithPreview.navigateTo] leaves hidden in graph-only layout; so that
 * layout switches to text-only first.
 */
class TektonSplitEditor(editor: TextEditor, preview: FileEditor) :
    TextEditorWithPreview(editor, preview, "Tekton", Layout.SHOW_EDITOR) {
    override fun navigateTo(navigatable: Navigatable) {
        if (getLayout() == Layout.SHOW_PREVIEW) {
            val hadFocus = UIUtil.isFocusAncestor(myPreview.component)
            setLayout(Layout.SHOW_EDITOR)
            // The graph had the focus; it is hidden now, so the text gets it.
            if (hadFocus) myEditor.preferredFocusedComponent?.let { IdeFocusManager.findInstanceByComponent(it).requestFocus(it, true) }
        }
        super.navigateTo(navigatable)
    }
}

/** The graph half of [TektonSplitEditorProvider]; not registered on its own, so it never opens as a tab of its own. */
class TektonGraphPreviewProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = isPipelineFile(file)
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = TektonGraphPreview(project, file)
    override fun getEditorTypeId() = "tekton-graph-preview"
    override fun getPolicy() = FileEditorPolicy.PLACE_AFTER_DEFAULT_EDITOR

    companion object {
        private val KIND = Regex("""(?m)^kind:\s*["']?(Pipeline|PipelineRun|EventListener)["']?\s*(#.*)?$""")
        private const val MAX_SIZE = 1 shl 20

        /**
         * Cheap check when a file opens: a YAML file with a top-level `kind: Pipeline`, `PipelineRun` or `EventListener`
         * line. Text only, so it works while indexing; a file that becomes a pipeline later gets the split
         * editor when reopened.
         */
        fun isPipelineFile(file: VirtualFile): Boolean {
            if (file is TektonGraphFile || !file.isValid || file.isDirectory || file.length > MAX_SIZE) return false
            if (!FileTypeRegistry.getInstance().isFileOfType(file, YAMLFileType.YML)) return false
            val text = FileDocumentManager.getInstance().getCachedDocument(file)?.charsSequence
                ?: runCatching { VfsUtilCore.loadText(file) }.getOrNull() ?: return false
            return KIND.containsMatchIn(text)
        }
    }
}

/** The graph preview: follows the file's text editor (pipeline under the caret, else the first). */
class TektonGraphPreview(project: Project, private val file: VirtualFile) : UserDataHolderBase(), FileEditor {
    val panel = TektonGraphPanel(project, null, file).also { Disposer.register(this, it) }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel
    override fun getName() = "Graph"
    override fun getFile() = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}
