package com.laamella.tekton.ide.graph

import com.intellij.openapi.util.text.StringUtil.escapeXmlEntities
import com.intellij.ui.ColorUtil
import com.laamella.tekton.analysis.*
import com.laamella.tekton.model.TaskTarget
import com.laamella.tekton.model.Unresolved

/** HTML for the info panel and tooltips. */
object InfoText {
    private fun esc(s: String) = escapeXmlEntities(s)
    private fun code(s: String) = "<code>${esc(s)}</code>"

    const val HINT = "Click a task, or a port to trace where its value comes from and where it goes. " +
        "Double-click navigates to the YAML."

    fun of(graph: PipelineGraph?, s: Selection?): String {
        if (graph == null || s == null) return HINT
        val n = graph.node(s.node) ?: return HINT
        return when (s) {
            is Selection.OfNode -> nodeInfo(graph, n)
            is Selection.OfPort -> {
                val ports = when {
                    s.workspace && n is TaskNode -> n.workspaces
                    s.side == PortSide.IN -> (n as? TaskNode)?.inputs ?: (n as? HasInputs)?.inputs
                    else -> (n as? TaskNode)?.outputs ?: (n as? HasOutputs)?.outputs
                } ?: emptyList()
                val p = ports.firstOrNull { it.name == s.port } ?: return HINT
                portInfo(graph, n, p, s.side, s.workspace)
            }
        }
    }

    private fun rows(title: String, lines: List<Pair<String, String>>): String = buildString {
        append("<html><b>").append(esc(title)).append("</b><table cellspacing='0' cellpadding='1'>")
        for ((k, v) in lines) append("<tr><td valign='top'><font color='gray'>").append(esc(k)).append("</font>&nbsp;&nbsp;</td><td>").append(v).append("</td></tr>")
        append("</table></html>")
    }

    private fun nodeInfo(graph: PipelineGraph, n: Node): String {
        val lines = ArrayList<Pair<String, String>>()
        if (n is ElementNode) return elementInfo(graph, n)
        if (n is TaskNode) {
            if (n.displayName != null) {
                lines += "name" to code(n.task.name)
                DisplayNames.written(n.task)?.takeIf { it != n.displayName }?.let { lines += "displayName" to code(it) }
            }
            DisplayNames.includeNames(n.task).takeIf { it.isNotEmpty() }?.let { names ->
                lines += "matrix names" to code(names.joinToString(", ")) + " <font color='gray'>(per matching combination)</font>"
            }
            lines += "ref" to code(n.task.target.display()) + when {
                n.isUnresolved -> when (val why = n.why) {
                    Unresolved.Pending -> " <font color='gray'>(resolving…)</font>"
                    Unresolved.Ignored -> " <font color='gray'>(ignored)</font>"
                    Unresolved.NoSource -> " <font color='gray'>(no task source serves it)</font>"
                    is Unresolved.Failed -> " <font color='gray'>(${esc(why.message)})</font>"
                    null -> (((n.task.target as? TaskTarget.TaskByRef)?.ref as? com.laamella.tekton.model.Ref.Local)?.version
                        ?.takeIf { it != "current" && it != "latest" }
                        ?.let { " <font color='gray'>(version ${esc(it)} not found)</font>" }
                        ?: " <font color='gray'>(not found)</font>")
                }
                n.isCustom -> " <font color='gray'>(custom task, not checked)</font>"
                else -> ""
            }
            n.resolved?.source?.file?.takeIf { n.task.target is TaskTarget.TaskByRef || n.task.target is TaskTarget.PipelineByRef }
                ?.let { lines += "from" to code(it.substringAfter("://").let { p -> if (p.length > 70) "…" + p.takeLast(69) else p }) }
            if (n.alsoIn.isNotEmpty()) lines += "also in" to n.alsoIn.joinToString("<br>") { esc(it) } + " <font color='gray'>(shadowed)</font>"
            if (n.isFinally) lines += "section" to "finally"
            if (n.task.runAfter.isNotEmpty()) lines += "runAfter" to code(n.task.runAfter.joinToString(", "))
            n.task.whenExprs.forEach { lines += "when" to code(it.display()) }
            val missing = n.inputs.filter { it.state == PortState.MISSING_REQUIRED }.map { it.name }
            if (missing.isNotEmpty()) lines += "missing" to "<font color='red'>required param ${esc(missing.joinToString(", "))} not passed</font>"
            val unknown = n.inputs.filter { it.state == PortState.UNKNOWN }.map { it.name }
            if (unknown.isNotEmpty()) lines += "unknown" to "<font color='red'>param ${esc(unknown.joinToString(", "))} not declared by the task</font>"
            if (n.workspaces.isNotEmpty()) lines += "workspaces" to code(n.workspaces.joinToString(", ") { it.name + " ← " + (it.literal ?: "?") })
            val steps = (n.resolved as? com.laamella.tekton.model.Task)?.steps ?: (n.task.target as? TaskTarget.InlineTask)?.spec?.steps
            steps?.takeIf { it.isNotEmpty() }?.let { s ->
                lines += "steps" to code(s.joinToString(", ") { st -> (st.name ?: "?") + (st.ref?.let { " → ${it.display()}" } ?: "") })
            }
            return rows(n.title, lines)
        }
        val downstream = graph.edges.filter { it.from.node == n.id }.map { it.to.node }.distinct()
        val upstream = graph.edges.filter { it.to.node == n.id }.map { it.from.node }.distinct()
        if (downstream.isNotEmpty()) lines += "used by" to code(downstream.joinToString(", "))
        if (upstream.isNotEmpty()) lines += "fed by" to code(upstream.joinToString(", "))
        return rows(n.title, lines)
    }

    private fun elementInfo(graph: PipelineGraph, n: ElementNode): String {
        val lines = ArrayList<Pair<String, String>>()
        lines += "kind" to esc(n.kind)
        n.resolved?.source?.file?.let { lines += "from" to code(it.substringAfter("://").let { p -> if (p.length > 70) "…" + p.takeLast(69) else p }) }
        if (n.unresolved) lines += "ref" to "<font color='gray'>(not found)</font>"
        n.lines.forEach { l -> lines += "" to code(l) }
        val downstream = graph.edges.filter { it.from.node == n.id }.mapNotNull { graph.node(it.to.node)?.title }.distinct()
        val upstream = graph.edges.filter { it.to.node == n.id }.mapNotNull { graph.node(it.from.node)?.title }.distinct()
        if (upstream.isNotEmpty()) lines += "from" to code(upstream.joinToString(", "))
        if (downstream.isNotEmpty()) lines += "to" to code(downstream.joinToString(", "))
        n.issues.forEach { f ->
            val color = when (f.severity) {
                Severity.ERROR -> ColorUtil.toHtmlColor(Colors.error)
                Severity.WARNING -> ColorUtil.toHtmlColor(Colors.warning)
                else -> "gray"
            }
            lines += f.ruleId to "<font color='$color'>${esc(f.message)}</font>"
        }
        return rows(n.title, lines)
    }

    private fun portInfo(graph: PipelineGraph, n: Node, p: Port, side: PortSide, ws: Boolean): String {
        val lines = ArrayList<Pair<String, String>>()
        p.type?.let { lines += "type" to it.name.lowercase() }
        p.expression?.let { lines += (if (ws) "bound to" else "value") to code(it) }
        if (p.derived) (p.filled ?: p.literal)?.let {
            val from = if (n is ElementNode) "trigger params, before the event" else "pipeline params, before the run"
            lines += "filled in" to code(it) + " <font color='gray'>($from)</font>"
        }
        val edges = graph.edges
        val from = edges.filter { it.to.node == n.id && it.to.port == p.name && (it.kind == EdgeKind.WORKSPACE) == ws }
            .map { it.from.node.pretty() + (it.from.port?.let { pt -> ".$pt" } ?: if (it.kind == EdgeKind.DATA) " (status)" else "") }
        val to = edges.filter { it.from.node == n.id && it.from.port == p.name }
            .map { it.to.node.pretty() + (it.to.port?.let { pt -> ".$pt" } ?: " (${it.kind.name.lowercase().replace('_', ' ')})") }
        if (side == PortSide.IN && from.isNotEmpty()) lines += "comes from" to code(from.joinToString(", "))
        if (side == PortSide.OUT && to.isNotEmpty()) lines += "goes to" to code(to.joinToString(", "))
        when (p.state) {
            PortState.DEFAULTED -> lines += "note" to if (ws) "optional, not bound" else "not passed; the task's default is used"
            PortState.MISSING_REQUIRED -> lines += "problem" to "<font color='red'>required ${if (ws) "workspace" else "param"}, not passed</font>"
            PortState.UNKNOWN -> lines += "problem" to "<font color='red'>not declared by ${if (n is TaskNode) "the task" else "the pipeline"}</font>"
            PortState.UNUSED -> lines += "note" to "never used"
            PortState.MATRIX -> lines += "note" to "matrix: fans out over the values"
            PortState.BOUND -> {}
        }
        if (p.inferred) lines += "note" to "inferred from references; the task is not resolved"
        val kind = if (ws) "workspace" else if (side == PortSide.IN) "input" else "output"
        return rows("${n.title}.${p.name}  ($kind)", lines)
    }

    private fun String.pretty() = when (this) {
        PARAMS -> "params"
        RESULTS -> "results"
        WORKSPACES -> "workspaces"
        else -> this
    }

    fun portTooltip(graph: PipelineGraph?, n: Node, p: PortBox): String? {
        val g = graph ?: return null
        return portInfo(g, n, p.port, p.side, p.workspace)
    }

    fun nodeTooltip(graph: PipelineGraph?, n: Node): String? = graph?.let { nodeInfo(it, n) }

    fun edgeTooltip(graph: PipelineGraph?, r: EdgeRoute): String {
        val e = r.edges.first()
        if (e.kind == EdgeKind.TRIGGER)
            return "<html>${esc(graph?.node(e.from.node)?.title ?: e.from.node)} → ${esc(graph?.node(e.to.node)?.title ?: e.to.node)}</html>"
        val head = "${e.from.node.pretty()}${e.from.port?.let { ".$it" } ?: ""} → ${e.to.node.pretty()}${e.to.port?.let { ".$it" } ?: ""}"
        val exprs = r.edges.mapNotNull { it.expression }.distinct()
        return "<html><b>${esc(e.kind.name.lowercase().replace('_', ' '))}</b> ${esc(head)}" +
            exprs.joinToString("") { "<br>${code(it)}" } + "</html>"
    }
}
