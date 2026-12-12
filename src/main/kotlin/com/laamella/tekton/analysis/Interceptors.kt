package com.laamella.tekton.analysis

import com.laamella.tekton.model.Interceptor

/**
 * What an interceptor checks before the trigger goes on, and which `extensions` it adds, as the core
 * interceptors do it (tektoncd-triggers pkg/interceptors). Any interceptor stops the trigger when its
 * response says not to continue (pkg/sink/sink.go:421-425, 578-580); only the core ones say when.
 */
object Interceptors {
    /** The ClusterInterceptors Triggers installs (tektoncd-triggers config/interceptors/core-interceptors.yaml). */
    private val CORE = setOf("cel", "github", "gitlab", "bitbucket", "slack")

    private fun core(i: Interceptor) = i.clusterScoped && i.label in CORE

    private fun list(v: Any?): List<String> = (v as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
    private fun map(v: Any?): Map<*, *>? = v as? Map<*, *>
    private fun secret(v: Any?): String? = map(v)?.let { it["secretName"]?.toString() ?: "?" }

    /** One line for the trigger's node: the interceptor and when it lets the event through. */
    fun line(i: Interceptor): String {
        val who = i.label + (i.name?.let { " ($it)" } ?: "")
        if (!core(i)) return "$who: only if it accepts the event"
        val p = i.params
        val events = list(p["eventTypes"]).takeIf { "eventTypes" in p }?.let { "event is " + it.joinToString(" or ").ifEmpty { "(none)" } }
        val checks = when (i.label) {
            // The filter must evaluate to true (cel/cel.go:160-169).
            "cel" -> listOfNotNull(p["filter"]?.toString()?.takeIf { it.isNotEmpty() })
            // eventTypes against X-Github-Event (github/github.go:133-147); with a secretRef, the
            // X-Hub-Signature-256 signature (151-176); githubOwners on pull_request and issue_comment (52, 238-290).
            "github" -> listOfNotNull(events, secret(p["secretRef"])?.let { "signed with secret $it" },
                "OWNERS check on pull_request, issue_comment".takeIf { map(p["githubOwners"])?.get("enabled")?.toString() == "true" })
            // eventTypes against X-Gitlab-Event (gitlab/gitlab.go:75-86); either secret is enough (97-123).
            "gitlab" -> listOfNotNull(events, listOfNotNull(secret(p["secretRef"]), secret(p["signingSecretRef"]))
                .takeIf { it.isNotEmpty() }?.let { "token or signature from secret " + it.joinToString(" or ") })
            // eventTypes against X-Event-Key (bitbucket/bitbucket.go:57-70); secretRef: X-Hub-Signature (72-95).
            "bitbucket" -> listOfNotNull(events, secret(p["secretRef"])?.let { "signed with secret $it" })
            // Every requested field must be in the form payload (slack/slack.go:62-75).
            "slack" -> listOf("payload has " + list(p["requestedFields"]).joinToString(", ").ifEmpty { "(no fields)" })
            else -> emptyList()
        }
        return if (checks.isEmpty()) who else "$who: only if " + checks.joinToString(" and ")
    }

    /**
     * The `extensions` keys a core interceptor adds: CEL overlays (cel/cel.go:174-256), GitHub's
     * `changed_files` (github/github.go:46, 190-232), Slack's requested fields (slack/slack.go:66-79).
     */
    fun extensions(i: Interceptor): List<String> {
        if (!core(i)) return emptyList()
        val p = i.params
        return when (i.label) {
            "cel" -> (p["overlays"] as? List<*>)?.mapNotNull { map(it)?.get("key")?.toString() } ?: emptyList()
            "github" -> listOfNotNull("changed_files".takeIf { map(p["addChangedFiles"])?.get("enabled")?.toString() == "true" })
            "slack" -> list(p["requestedFields"])
            else -> emptyList()
        }
    }
}
