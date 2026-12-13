package com.laamella.tekton.ide.graph

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import com.laamella.tekton.analysis.Point
import com.laamella.tekton.analysis.ViewOptions

/**
 * View toggles and dragged node positions, stored per project in workspace state (design §8.1).
 * The last-used toggles become the defaults for graph windows opened later. Node positions are
 * offsets on top of the automatic layout, per graph (see [TektonGraphPanel] for the key).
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

        /** Graph key → "nodeId\tdx,dy" lines. */
        var positions by map<String, String>()

        /** Says that the contents of a collection changed, so that the state is saved. */
        fun markChanged() = incrementModificationCount()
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

    fun offsets(graphKey: String): Map<String, Point> =
        state.positions[graphKey]?.lines()?.mapNotNull { line ->
            val tab = line.lastIndexOf('\t').takeIf { it > 0 } ?: return@mapNotNull null
            val xy = line.substring(tab + 1).split(',').mapNotNull { it.toIntOrNull() }
            if (xy.size == 2) line.substring(0, tab) to Point(xy[0], xy[1]) else null
        }?.toMap() ?: emptyMap()

    fun setOffsets(graphKey: String, offsets: Map<String, Point>) {
        val moved = offsets.filterValues { it.x != 0 || it.y != 0 }
        if (moved.isEmpty()) state.positions.remove(graphKey)
        else state.positions[graphKey] = moved.entries.joinToString("\n") { (id, p) -> "$id\t${p.x},${p.y}" }
        state.markChanged()
    }

    companion object {
        fun getInstance(project: Project): TektonViewSettings = project.service()
    }
}
