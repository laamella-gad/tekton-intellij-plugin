package com.laamella.tekton.ide.structure

import com.intellij.icons.AllIcons
import com.intellij.ide.structureView.*
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.loader.maps
import com.laamella.tekton.loader.map
import com.laamella.tekton.loader.seq
import com.laamella.tekton.loader.str
import org.jetbrains.yaml.psi.YAMLDocument
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLMapping
import org.jetbrains.yaml.psi.YAMLScalar
import javax.swing.Icon

/**
 * Structure view for YAML files holding Tekton resources (design §8.3). Returns null for other
 * YAML files, so the platform falls back to the plain YAML structure view.
 */
class TektonStructureViewProvider : StructureViewBuilderProvider {
    override fun getStructureViewBuilder(fileType: FileType, file: VirtualFile, project: Project): StructureViewBuilder? {
        val psi = PsiManager.getInstance(project).findFile(file) as? YAMLFile ?: return null
        if (psi.documents.none { PsiLoader.header(it) != null }) return null
        return object : TreeBasedStructureViewBuilder() {
            override fun createStructureViewModel(editor: Editor?): StructureViewModel = TektonStructureViewModel(psi, editor)
            override fun isRootNodeShown() = false
        }
    }
}

class TektonStructureViewModel(file: YAMLFile, editor: Editor?) :
    StructureViewModelBase(file, editor, FileElement(file)), StructureViewModel.ElementInfoProvider {
    init {
        withSorters(Sorter.ALPHA_SORTER)
    }

    override fun isAlwaysShowsPlus(element: StructureViewTreeElement) = false
    override fun isAlwaysLeaf(element: StructureViewTreeElement) = element is Leaf
}

/** A tree element pointing at a PSI element; navigation and autoscroll come from the PSI element. */
abstract class Element(val psi: PsiElement) : StructureViewTreeElement, ItemPresentation {
    override fun getValue(): Any = psi
    override fun getPresentation(): ItemPresentation = this
    override fun navigate(requestFocus: Boolean) {
        (psi as? Navigatable)?.navigate(requestFocus)
    }
    override fun canNavigate() = (psi as? Navigatable)?.canNavigate() ?: false
    override fun canNavigateToSource() = canNavigate()
    override fun getIcon(unused: Boolean): Icon? = null
    override fun getLocationString(): String? = null
}

private class FileElement(val file: YAMLFile) : Element(file) {
    override fun getPresentableText() = file.name
    override fun getChildren(): Array<TreeElement> =
        file.documents.mapNotNull { d -> PsiLoader.header(d)?.let { (_, kind) -> ResourceElement(d, kind) } }.toTypedArray()
}

private class Leaf(psi: PsiElement, private val text: String, private val location: String?, private val icon: Icon?) : Element(psi) {
    override fun getPresentableText() = text
    override fun getLocationString() = location
    override fun getIcon(unused: Boolean) = icon
    override fun getChildren(): Array<TreeElement> = emptyArray()
}

private class Group(psi: PsiElement, private val text: String, private val icon: Icon?, private val kids: List<TreeElement>) : Element(psi) {
    override fun getPresentableText() = text
    override fun getIcon(unused: Boolean) = icon
    override fun getLocationString() = kids.size.toString()
    override fun getChildren(): Array<TreeElement> = kids.toTypedArray()
}

private class ResourceElement(val doc: YAMLDocument, val kind: String) : Element(doc) {
    override fun getPresentableText() = PsiLoader.nameOf(doc) ?: "(unnamed)"
    override fun getLocationString() = kind
    override fun getIcon(unused: Boolean): Icon = when (kind) {
        "Pipeline", "PipelineRun" -> AllIcons.Nodes.Folder
        else -> AllIcons.Nodes.Function
    }

    override fun getChildren(): Array<TreeElement> {
        val top = doc.topLevelValue as? YAMLMapping ?: return emptyArray()
        var spec = top.map("spec") ?: return emptyArray()
        val out = ArrayList<TreeElement>()
        if (kind == "PipelineRun") {
            spec.map("pipelineRef")?.let { r ->
                out += Leaf(r, "pipelineRef", r.str("name") ?: r.str("resolver"), AllIcons.Nodes.Related)
            }
            params(spec, "Params", valueKey = "value")?.let { out += it }
            spec = spec.map("pipelineSpec") ?: return out.toTypedArray()
            params(spec, "Pipeline Params", valueKey = null)?.let { out += it }
        } else {
            params(spec, "Params", valueKey = null)?.let { out += it }
        }
        named(spec, "workspaces", "Workspaces", AllIcons.Nodes.Folder)?.let { out += it }
        named(spec, "results", "Results", AllIcons.Nodes.Variable) { m -> m.str("value") }?.let { out += it }
        tasks(spec, "tasks", "Tasks")?.let { out += it }
        tasks(spec, "finally", "Finally")?.let { out += it }
        named(spec, "steps", "Steps", AllIcons.Nodes.Method) { m -> m.str("image") ?: m.map("ref")?.str("name") }?.let { out += it }
        return out.toTypedArray()
    }

    private fun params(spec: YAMLMapping, title: String, valueKey: String?): Group? =
        named(spec, "params", title, AllIcons.Nodes.Parameter) { m ->
            if (valueKey != null) (m.getKeyValueByKey(valueKey)?.value as? YAMLScalar)?.textValue
            else m.str("type")
        }

    private fun named(spec: YAMLMapping, key: String, title: String, icon: Icon, loc: (YAMLMapping) -> String? = { null }): Group? {
        val kv = spec.getKeyValueByKey(key) ?: return null
        val items = spec.seq(key).maps().map { m -> Leaf(m, m.str("name") ?: "?", loc(m), icon) }
        return Group(kv, title, AllIcons.Nodes.Folder, items)
    }

    private fun tasks(spec: YAMLMapping, key: String, title: String): Group? {
        val kv = spec.getKeyValueByKey(key) ?: return null
        val items = spec.seq(key).maps().map { m ->
            val ref = m.map("taskRef")?.let { r -> r.str("name") ?: r.str("resolver")?.let { "$it resolver" } }
                ?: m.map("pipelineRef")?.let { r -> r.str("name") ?: r.str("resolver")?.let { "$it resolver" } }
                ?: if (m.map("taskSpec") != null) "inline" else if (m.map("pipelineSpec") != null) "inline pipeline" else null
            Leaf(m, m.str("name") ?: "?", ref?.let { "→ $it" }, AllIcons.Nodes.Class)
        }
        return Group(kv, title, AllIcons.Nodes.Folder, items)
    }
}
