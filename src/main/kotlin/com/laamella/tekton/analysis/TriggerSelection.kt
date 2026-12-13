package com.laamella.tekton.analysis

import com.laamella.tekton.model.EventListener
import com.laamella.tekton.model.LabelExpression
import com.laamella.tekton.model.LabelSelector
import com.laamella.tekton.model.Trigger
import com.laamella.tekton.model.TriggerSelector

/** Which Trigger resources an EventListener or one of its groups serves, as tektoncd-triggers pkg/sink/sink.go:362-409 selects them. */
object TriggerSelection {

    /**
     * True if [selector], of [listener] or of one of its groups, selects [t].
     *
     * Deviation: YAML that is applied with `-n` has no namespace in it. One that isn't written is unknown
     * here, and rules nothing out.
     */
    fun selects(selector: TriggerSelector, listener: EventListener, t: Trigger): Boolean {
        val namespaces = when {
            selector.namespaces == listOf("*") -> null
            selector.namespaces.isNotEmpty() -> selector.namespaces
            selector.labels == null -> return false
            else -> listener.namespace?.let { listOf(it) }
        }
        return (namespaces == null || t.namespace == null || t.namespace in namespaces) &&
            (selector.labels == null || matches(selector.labels, t.labels))
    }

    /** `LabelSelectorAsSelector` in k8s.io/apimachinery pkg/apis/meta/v1/helpers.go: every requirement must hold. */
    private fun matches(s: LabelSelector, labels: Map<String, String>) =
        s.matchLabels.all { (k, v) -> labels[k] == v } && s.matchExpressions.all { matches(it, labels) }

    /** `Requirement.Matches` in k8s.io/apimachinery pkg/labels/selector.go. An invalid one fails the whole selection. */
    private fun matches(e: LabelExpression, labels: Map<String, String>) = when (e.operator) {
        "In" -> labels[e.key] in e.values
        "NotIn" -> e.values.isNotEmpty() && labels[e.key] !in e.values
        "Exists" -> e.values.isEmpty() && e.key in labels
        "DoesNotExist" -> e.values.isEmpty() && e.key !in labels
        else -> false
    }

    /** [selector] as a line in the graph, with label selectors written as kubectl does; null if it selects nothing. */
    fun line(selector: TriggerSelector): String? {
        if (selector.labels == null && selector.namespaces.isEmpty()) return null
        val labels = selector.labels?.let { l ->
            l.matchLabels.map { "${it.key}=${it.value}" } + l.matchExpressions.map { e ->
                when (e.operator) {
                    "In", "NotIn" -> "${e.key} ${e.operator.lowercase()} (${e.values.joinToString(", ")})"
                    "Exists" -> e.key
                    "DoesNotExist" -> "!${e.key}"
                    else -> "${e.key} ${e.operator} (${e.values.joinToString(", ")})"
                }
            }
        }.orEmpty()
        return "selects " + labels.joinToString(", ").ifEmpty { "all Triggers" } + when {
            selector.namespaces.isEmpty() -> ""
            selector.namespaces == listOf("*") -> " in all namespaces"
            else -> " in namespace" + (if (selector.namespaces.size == 1) " " else "s ") + selector.namespaces.joinToString(", ")
        }
    }
}
