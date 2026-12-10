package com.laamella.tekton.loader

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.*
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor
import com.laamella.tekton.model.TektonResource
import org.jetbrains.yaml.YAMLFileType
import org.jetbrains.yaml.psi.YAMLFile

/** Maps `Kind/name` of every Tekton document to the files that declare it (design §5.1). */
class TektonResourceIndex : ScalarIndexExtension<String>() {
    override fun getName(): ID<String, Void> = NAME

    override fun getIndexer(): DataIndexer<String, Void, FileContent> = DataIndexer { content ->
        val file = content.psiFile as? YAMLFile ?: return@DataIndexer emptyMap()
        val out = HashMap<String, Void?>()
        for (doc in file.documents) {
            val (_, kind) = PsiLoader.header(doc) ?: continue
            val name = PsiLoader.nameOf(doc) ?: continue
            out[key(kind, name)] = null
        }
        out
    }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE
    override fun getVersion(): Int = 1
    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(YAMLFileType.YML)
    override fun dependsOnFileContent(): Boolean = true

    companion object {
        val NAME: ID<String, Void> = ID.create("com.laamella.tekton.resources")

        fun key(kind: String, name: String) = "$kind/$name"

        fun files(project: Project, kind: String, name: String): Collection<VirtualFile> =
            FileBasedIndex.getInstance().getContainingFiles(NAME, key(kind, name), GlobalSearchScope.projectScope(project))

        /** All resources of the given kinds in the project, in a stable order. Read action required. */
        fun all(project: Project, kinds: Set<String>): List<LoadedResource> {
            val index = FileBasedIndex.getInstance()
            val scope = GlobalSearchScope.projectScope(project)
            val files = LinkedHashSet<VirtualFile>()
            index.getAllKeys(NAME, project).filter { it.substringBefore('/') in kinds }.sorted().forEach { k ->
                files += index.getContainingFiles(NAME, k, scope)
            }
            val psi = PsiManager.getInstance(project)
            return files.sortedBy { it.path }.flatMap { vf ->
                (psi.findFile(vf) as? YAMLFile)?.let { PsiLoader.load(it) } ?: emptyList()
            }.filter { it.resource.kind in kinds }
        }

        /** All resources with the given kinds and name, in path order. Read action required. */
        fun findAll(project: Project, kinds: Collection<String>, name: String): List<TektonResource> {
            val psi = PsiManager.getInstance(project)
            return kinds.flatMap { kind ->
                files(project, kind, name).sortedBy { it.path }.flatMap { vf ->
                    val f = psi.findFile(vf) as? YAMLFile ?: return@flatMap emptyList()
                    PsiLoader.load(f).map { it.resource }.filter { it.kind == kind && it.name == name }
                }
            }
        }

        /** Finds a resource by kind and name. Read action required. */
        fun find(project: Project, kinds: Collection<String>, name: String): TektonResource? {
            val psi = PsiManager.getInstance(project)
            for (kind in kinds) for (vf in files(project, kind, name)) {
                val f = psi.findFile(vf) as? YAMLFile ?: continue
                PsiLoader.load(f).firstOrNull { it.resource.kind == kind && it.resource.name == name }?.let { return it.resource }
            }
            return null
        }
    }
}
