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
import com.intellij.openapi.vfs.DeprecatedVirtualFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.annotations.RequiresReadLock
import com.intellij.util.containers.ContainerUtil
import com.laamella.tekton.loader.TektonResourceIndex
import com.laamella.tekton.model.Pipeline
import com.laamella.tekton.model.PipelineRun
import java.beans.PropertyChangeListener
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentMap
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
 *
 * It lives in [TektonGraphFileSystem], so its URL can be resolved again: the IDE reopens the tabs of
 * the last session by URL (`EditorsSplitters.resolveFileOrLogError`). Get one through
 * [TektonGraphFileSystem.fileFor], so that a target has one file and so one tab.
 */
class TektonGraphFile(
    val target: GraphTarget,
    title: String = target.name,
    /** The pipeline's `spec.displayName`, shown in the tab's tooltip. */
    val displayName: String? = null,
) : LightVirtualFile(title, TektonGraphFileType, "") {
    init { isWritable = false }

    override fun getFileSystem(): VirtualFileSystem = TektonGraphFileSystem.getInstance()
    override fun getPath(): String = TektonGraphFileSystem.pathOf(this)
}

/**
 * Resolves `tekton-graph://Kind/name?file=…&title=…&display=…` URLs to [TektonGraphFile]s. Read-only:
 * the files are views, there is nothing on disk.
 */
class TektonGraphFileSystem : DeprecatedVirtualFileSystem() {
    // Weak values: a file nobody holds (no open tab, no history entry) is made again when asked for.
    private val files: ConcurrentMap<GraphTarget, TektonGraphFile> = ContainerUtil.createConcurrentWeakValueMap()

    /** The one file of [target]; [title] and [displayName] are used only when it is made. */
    fun fileFor(target: GraphTarget, title: String = target.name, displayName: String? = null): TektonGraphFile =
        files.computeIfAbsent(target) { TektonGraphFile(it, title, displayName) }

    override fun getProtocol() = PROTOCOL

    /** The file of [path], or null when the YAML file it shows is gone. */
    override fun findFileByPath(path: String): VirtualFile? {
        val kindName = path.substringBefore('?').trimStart('/')
        val kind = kindName.substringBefore('/', "")
        val name = kindName.substringAfter('/', "")
        val query = path.substringAfter('?', "").split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), UTF_8) }
        val fileUrl = query["file"] ?: return null
        if (kind.isEmpty() || name.isEmpty() || VirtualFileManager.getInstance().findFileByUrl(fileUrl) == null) return null
        return fileFor(GraphTarget(kind, name, fileUrl), query["title"] ?: name, query["display"])
    }

    override fun refreshAndFindFileByPath(path: String) = findFileByPath(path)
    override fun refresh(asynchronous: Boolean) {}
    override fun extractPresentableUrl(path: String) = findFileByPath(path)?.let { (it as TektonGraphFile).target.toString() } ?: path
    override fun isReadOnly() = true

    override fun deleteFile(requestor: Any?, vFile: VirtualFile) = readOnly()
    override fun moveFile(requestor: Any?, vFile: VirtualFile, newParent: VirtualFile) = readOnly()
    override fun renameFile(requestor: Any?, vFile: VirtualFile, newName: String) = readOnly()
    override fun createChildFile(requestor: Any?, vDir: VirtualFile, fileName: String): VirtualFile = readOnly()
    override fun createChildDirectory(requestor: Any?, vDir: VirtualFile, dirName: String): VirtualFile = readOnly()
    override fun copyFile(requestor: Any?, virtualFile: VirtualFile, newParent: VirtualFile, copyName: String): VirtualFile = readOnly()
    private fun readOnly(): Nothing = throw IOException("Tekton graph tabs are read-only")

    companion object {
        const val PROTOCOL = "tekton-graph"

        fun getInstance(): TektonGraphFileSystem = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as TektonGraphFileSystem

        fun pathOf(file: TektonGraphFile): String {
            fun enc(s: String) = URLEncoder.encode(s, UTF_8)
            val t = file.target
            val display = file.displayName?.let { "&display=${enc(it)}" } ?: ""
            return "${enc(t.kind)}/${enc(t.name)}?file=${enc(t.fileUrl)}&title=${enc(file.name)}$display"
        }
    }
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

/** Opens graph tabs: one per Pipeline, PipelineRun or trigger resource. */
@Service(Service.Level.PROJECT)
class TektonGraphService(private val project: Project) {
    /** Opens the tab of [target], or focuses it when it is already open; then selects the node [select], if given. */
    fun open(target: GraphTarget, select: String? = null) {
        fun show(file: TektonGraphFile) {
            val editors = FileEditorManager.getInstance(project).openFile(file, true)
            select?.let { id -> editors.filterIsInstance<TektonGraphEditor>().forEach { it.panel.selectNode(id) } }
        }
        val open = FileEditorManager.getInstance(project).openFiles.filterIsInstance<TektonGraphFile>().firstOrNull { it.target == target }
        open?.let { show(it); return }
        ReadAction.nonBlocking<Pair<String, String?>> { titleOf(target) to displayNameOf(target) }
            .inSmartMode(project).expireWith(project)
            .finishOnUiThread(ModalityState.nonModal()) { (title, displayName) ->
                show(TektonGraphFileSystem.getInstance().fileFor(target, title, displayName))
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
