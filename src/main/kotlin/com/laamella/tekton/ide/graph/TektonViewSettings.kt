package com.laamella.tekton.ide.graph

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import com.laamella.tekton.analysis.ViewOptions

/**
 * View toggles, stored per project in workspace state (design §8.1). The last-used toggles become
 * the defaults for graph windows opened later.
 */
@Service(Service.Level.PROJECT)
@State(name = "TektonGraphView", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class TektonViewSettings : SimplePersistentStateComponent<TektonViewSettings.S>(S()) {
    class S : BaseState() {
        var pipelineParams by property(true)
        var pipelineResults by property(false)
        var workspaces by property(false)
        var literals by property(true)
        var collapse by property(false)
    }

    var options: ViewOptions
        get() = ViewOptions(state.pipelineParams, state.pipelineResults, state.workspaces, state.literals, state.collapse)
        set(o) {
            state.pipelineParams = o.pipelineParams
            state.pipelineResults = o.pipelineResults
            state.workspaces = o.workspaces
            state.literals = o.literals
            state.collapse = o.collapse
        }

    companion object {
        fun getInstance(project: Project): TektonViewSettings = project.service()
    }
}
