package com.laamella.tekton.ide.sources

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import com.laamella.tekton.sources.Source
import com.laamella.tekton.sources.SourceType

/** One task source as stored in the settings XML. */
@Tag("source")
class SourceBean() {
    var type: String = SourceType.DIR.name
    var location: String = ""
    var option: String = ""

    constructor(s: Source) : this() {
        type = s.type.name; location = s.location; option = s.option
    }

    fun toSource(): Source? = SourceType.entries.firstOrNull { it.name == type }?.let { Source(it, location, option) }
}

/** Sources and ignore patterns of one scope (design §6.1, §9). */
class SourcesState : BaseState() {
    @get:XCollection(style = XCollection.Style.v2)
    var sources by list<SourceBean>()

    @get:XCollection(style = XCollection.Style.v2, elementName = "ignore")
    var ignores by list<String>()

    /** Global scope only: no fetching, cached content still used. */
    var offline by property(false)

    /** Says that the contents of a collection changed, so that the state is saved. */
    fun markChanged() = incrementModificationCount()
}

abstract class SourcesSettings : SimplePersistentStateComponent<SourcesState>(SourcesState()) {
    val sources: List<Source> get() = state.sources.mapNotNull { it.toSource() }
    val ignores: List<String> get() = state.ignores.filter { it.isNotBlank() }

    fun update(sources: List<Source>, ignores: List<String>) {
        state.sources = sources.map(::SourceBean).toMutableList()
        state.ignores = ignores.filter { it.isNotBlank() }.toMutableList()
        state.markChanged()
    }

    fun add(source: Source) = update(sources + source, ignores)
    fun ignore(pattern: String) = update(sources, ignores + pattern)
}

/** Shared with the team via `.idea/tekton-viewer.xml`. */
@Service(Service.Level.PROJECT)
@State(name = "TektonTaskSources", storages = [Storage("tekton-viewer.xml")])
class ProjectSourcesSettings : SourcesSettings() {
    companion object {
        fun getInstance(project: Project): ProjectSourcesSettings = project.service()
    }
}

/** Applies to all projects, after the project sources. */
@Service(Service.Level.APP)
@State(name = "TektonTaskSources", storages = [Storage("tekton-viewer.xml")])
class GlobalSourcesSettings : SourcesSettings() {
    var offline: Boolean
        get() = state.offline
        set(v) { state.offline = v }

    companion object {
        fun getInstance(): GlobalSourcesSettings = ApplicationManager.getApplication().service()
    }
}
