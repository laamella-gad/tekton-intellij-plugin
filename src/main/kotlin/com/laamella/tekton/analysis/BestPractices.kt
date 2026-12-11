package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

/**
 * Best-practice rules TKN-B001..B011 (design §7.2). PSI-free. Most rules read a Task's [Task.texts]
 * by path: `steps.N.image`, `sidecars.N.script`, `stepTemplate.securityContext.runAsUser`, ...
 * TKN-B012 needs the Triggers model and comes with M6.
 */
internal class BestPractices(private val ctx: LintContext, private val out: MutableList<Finding>) {
    private fun add(id: String, sev: Severity, msg: String, src: SourceRef, ref: String? = null) {
        out += Finding(id, sev, msg, src, ref)
    }

    fun resource(r: TektonResource) {
        when (r) {
            is Task -> task(r, r.nameSource, standalone = true)
            is Pipeline -> pipeline(r, standalone = true)
            is PipelineRun -> {
                r.pipelineSpec?.let { pipeline(it, standalone = false) }
                r.params.forEach { p -> p.value.strings().forEach { credential(it.text, it.source) } }
            }
            is StepAction -> stepAction(r)
            is TaskRun -> {
                r.taskSpec?.let { task(it, it.source, standalone = false) }
                r.params.forEach { p -> p.value.strings().forEach { credential(it.text, it.source) } }
            }
            is TriggerTemplate -> r.templates.forEach { t -> t.resource?.let { resource(it) } }
            is Trigger -> r.spec.template?.spec?.let { resource(it) }
            is EventListener -> r.triggers.forEach { t -> t.template?.spec?.let { resource(it) } }
            is TriggerBinding, is OtherResource -> {}
        }
    }

    /** A StepAction is one container: the same image, security and script rules as a step. */
    private fun stepAction(sa: StepAction) {
        for (text in sa.texts) {
            when {
                text.path == "image" -> image(text)
                text.path.startsWith("securityContext.") -> security(text)
                text.path == "script" -> script(text) // params cannot occur in it (TKN-S021), so no B010
            }
            credential(text.text, text.source)
        }
        sa.params.forEach(::secretParam)
        descriptions(sa.description, "StepAction", sa.nameSource, sa.params)
    }

    // ---- Task scope ----

    /** [anchor] is where Task-wide findings go: the Task's name, or the PipelineTask's name for a `taskSpec`. */
    private fun task(t: Task, anchor: SourceRef, standalone: Boolean) {
        for (text in t.texts) {
            val container = CONTAINER.find(text.path)?.value
            when {
                container != null && text.path == "${container}image" -> image(text)
                container != null && text.path.startsWith("${container}securityContext.") -> security(text)
                container != null && text.key == "script" -> {
                    script(text)
                    scriptParams(text)
                }
            }
            credential(text.text, text.source)
        }
        resources(t, anchor)
        t.params.forEach(::secretParam)
        if (standalone) {
            namespace(t.namespace, "Task")
            descriptions(t.description, "Task", t.nameSource, t.params)
        }
    }

    /** TKN-B001, B002. */
    private fun image(text: Text) {
        val image = text.text.trim()
        if (image.isEmpty() || image.contains("$(")) return
        if (image.contains("@sha256:")) return
        val last = image.substringAfterLast('/')
        val tag = if (last.contains(':')) last.substringAfter(':') else null
        when (tag) {
            null -> add("TKN-B001", Severity.WARNING, "Image '$image' has no tag, so it means :latest; pin a version", text.source)
            "latest" -> add("TKN-B001", Severity.WARNING, "Image '$image' uses :latest; pin a version", text.source)
            else -> add("TKN-B002", Severity.WEAK, "Image '$image' is not pinned by digest (@sha256:…)", text.source)
        }
    }

    /** TKN-B004 (privileged), TKN-B013 (root: often intended, so weak). */
    private fun security(text: Text) {
        val v = text.text.trim().lowercase()
        when (text.key) {
            "privileged" -> if (v == "true") add("TKN-B004", Severity.WARNING, "Privileged container", text.source)
            "allowPrivilegeEscalation" -> if (v == "true") add("TKN-B004", Severity.WARNING, "Privilege escalation allowed", text.source)
            "runAsUser" -> if (v == "0") add("TKN-B013", Severity.WEAK, "Runs as root (runAsUser: 0)", text.source)
            "runAsNonRoot" -> if (v == "false") add("TKN-B013", Severity.WEAK, "runAsNonRoot is false", text.source)
        }
    }

    /** TKN-B003: every step needs computeResources, unless the stepTemplate gives defaults. */
    private fun resources(t: Task, anchor: SourceRef) {
        if (t.steps.isEmpty()) return
        fun has(prefix: String) = t.texts.any { it.path.startsWith("${prefix}computeResources.") || it.path.startsWith("${prefix}resources.") }
        if (has("stepTemplate.")) return
        val missing = t.steps.indices.filter { !has("steps.$it.") }
        if (missing.isEmpty()) return
        val names = missing.map { t.steps[it].name ?: "#${it + 1}" }
        val which = if (missing.size == t.steps.size) "No step sets" else "Step${if (names.size > 1) "s" else ""} ${names.joinToString(", ")} without"
        add("TKN-B003", Severity.WEAK, "$which computeResources, and no stepTemplate default", anchor)
    }

    /** TKN-B007: only explicit shell shebangs; without one Tekton itself prepends `set -e`. */
    private fun script(text: Text) {
        val lines = text.text.lines()
        val shebang = lines.firstOrNull()?.trim()?.takeIf { it.startsWith("#!") } ?: return
        val words = shebang.removePrefix("#!").trim().split(Regex("\\s+"))
        val interpreter = (if (words.first().endsWith("/env")) words.getOrNull(1) else words.first())?.substringAfterLast('/') ?: return
        if (interpreter !in SHELLS) return
        if (words.drop(1).any { ERREXIT_FLAG.matches(it) }) return
        val body = lines.drop(1).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (body.any { SET_E.containsMatchIn(it) }) return
        if (body.size <= 1) return // one command: its exit code is the script's
        add("TKN-B007", Severity.WEAK, "Shell script without 'set -e': a failing command does not fail the step", text.source, shebang)
    }

    /** TKN-B010. */
    private fun scriptParams(text: Text) {
        for (r in VarRefs.find(text.text)) if (r is VarRef.Param && !r.star)
            add("TKN-B010", Severity.WEAK,
                "Param '${r.name}' is pasted into the script, so its value can inject commands; pass it through env", text.source, r.text)
    }

    /** TKN-B005: names. */
    private fun secretParam(p: ParamSpec) {
        if (p.implicit || !looksLikeSecret(p.name)) return
        // "Name of the Secret with the token": the param names a Secret, which is what we want.
        if (p.description?.contains("secret", ignoreCase = true) == true) return
        add("TKN-B005", Severity.WARNING,
            "Param '${p.name}' looks like a secret; params are visible in the run, use a Secret (workspace or env secretKeyRef)", p.nameSource)
    }

    /** TKN-B005: values. */
    private fun credential(s: String, src: SourceRef) {
        for ((what, re) in CREDENTIALS) {
            val m = re.find(s) ?: continue
            add("TKN-B005", Severity.WARNING, "Looks like a hard-coded $what; use a Secret", src, m.value.take(40))
            return
        }
    }

    /** TKN-B008. */
    private fun namespace(ns: Text?, kind: String) {
        ns ?: return
        add("TKN-B008", Severity.WEAK, "$kind has a hard-coded namespace; leave it out and apply with -n", ns.source)
    }

    /** TKN-B009. */
    private fun descriptions(description: String?, kind: String, nameSource: SourceRef, params: List<ParamSpec>) {
        if (description.isNullOrBlank()) add("TKN-B009", Severity.WEAK, "$kind has no description", nameSource)
        params.filter { !it.implicit && it.description.isNullOrBlank() }
            .forEach { add("TKN-B009", Severity.WEAK, "Param '${it.name}' has no description", it.nameSource) }
    }

    // ---- Pipeline scope ----

    private fun pipeline(p: Pipeline, standalone: Boolean) {
        p.params.forEach { secretParam(it); it.default?.strings()?.forEach { s -> credential(s.text, s.source) } }
        if (standalone) {
            namespace(p.namespace, "Pipeline")
            descriptions(p.description, "Pipeline", p.nameSource, p.params)
        }
        for (pt in p.allTasks) {
            pt.texts.forEach { credential(it.text, it.source) }
            when (val t = pt.target) {
                is TaskTarget.InlineTask -> {
                    task(t.spec, pt.nameSource, standalone = false)
                    if (t.spec.steps.size > MAX_INLINE_STEPS)
                        add("TKN-B011", Severity.INFO, "Embedded taskSpec has ${t.spec.steps.size} steps; consider a separate Task", pt.nameSource)
                }
                is TaskTarget.InlinePipeline -> pipeline(t.spec, standalone = false)
                else -> {}
            }
        }
        races(p, p.tasks)
        races(p, p.finally)
    }

    /**
     * TKN-B006: tasks that may run at the same time (no runAfter / result-ref path between them)
     * and bind the same pipeline workspace without `readOnly` and without distinct `subPath`s.
     * Only tasks whose workspace declarations are known (resolved or embedded) count.
     */
    private fun races(p: Pipeline, tasks: List<PipelineTask>) {
        if (tasks.size < 2) return
        val names = tasks.map { it.name }.toSet()
        val direct = tasks.associate { pt ->
            val refs = (pt.texts + ((pt.target as? TaskTarget.InlineTask)?.spec?.texts ?: emptyList()))
                .flatMap { VarRefs.find(it.text) }.filterIsInstance<VarRef.TaskResult>().map { it.task }
            pt.name to (pt.runAfter + refs).filter { it in names && it != pt.name }.toSet()
        }
        val reach = HashMap<String, Set<String>>()
        fun up(n: String, seen: MutableSet<String> = HashSet()): Set<String> = reach[n] ?: run {
            if (!seen.add(n)) return emptySet()
            val all = HashSet<String>()
            for (d in direct[n].orEmpty()) { all += d; all += up(d, seen) }
            all.also { reach[n] = it }
        }
        fun ordered(a: String, b: String) = a in up(b) || b in up(a)

        data class Writer(val pt: PipelineTask, val binding: WorkspaceBinding)
        val writers = tasks.flatMap { pt ->
            if (pt.matrix != null) return@flatMap emptyList()
            val decls = when (val t = pt.target) {
                is TaskTarget.InlineTask -> t.spec.workspaces
                is TaskTarget.TaskByRef -> (ctx.resolver.resolve(t.ref, false) as? Task)?.workspaces ?: return@flatMap emptyList()
                else -> return@flatMap emptyList()
            }
            pt.workspaces.filter { b -> decls.any { it.name == b.name && !it.readOnly } }.map { Writer(pt, it) }
        }
        for ((ws, group) in writers.groupBy { it.binding.workspace }) {
            if (ws == null || p.workspaces.none { it.name == ws }) continue
            for (i in group.indices) for (j in i + 1 until group.size) {
                val a = group[i]
                val b = group[j]
                if (a.pt.name == b.pt.name || ordered(a.pt.name, b.pt.name) || exclusive(a.pt, b.pt)) continue
                if (a.binding.subPath != null && b.binding.subPath != null && a.binding.subPath != b.binding.subPath) continue
                add("TKN-B006", Severity.WEAK,
                    "Tasks '${a.pt.name}' and '${b.pt.name}' may run at the same time and both write workspace '$ws'; add runAfter, readOnly, or distinct subPaths",
                    b.binding.source)
            }
        }
    }

    /** `when` guards that cannot both hold: same input, `in` vs `notin` the same values, or `in` disjoint values. */
    private fun exclusive(a: PipelineTask, b: PipelineTask): Boolean = a.whenExprs.any { wa ->
        wa.cel == null && b.whenExprs.any { wb ->
            wb.cel == null && wa.input == wb.input && when (setOf(wa.operator, wb.operator)) {
                setOf("in", "notin") -> wa.values.toSet() == wb.values.toSet()
                setOf("in") -> wa.values.intersect(wb.values.toSet()).isEmpty()
                else -> false
            }
        }
    }

    companion object {
        const val MAX_INLINE_STEPS = 5

        private val CONTAINER = Regex("""^(steps\.\d+\.|sidecars\.\d+\.|stepTemplate\.)""")
        private val SHELLS = setOf("sh", "bash", "ash", "dash", "zsh", "ksh")
        private val ERREXIT_FLAG = Regex("""-[a-zA-Z]*e[a-zA-Z]*""")
        private val SET_E = Regex("""^set\s+(.*\s)?(-[a-zA-Z]*e[a-zA-Z]*|-o\s+errexit)(\s|$)""")

        private val SECRET_WORDS = setOf("password", "passwd", "passphrase", "token", "apikey", "privatekey", "accesskey", "clientsecret", "secretkey")
        private val PAIRS = mapOf("api" to "key", "private" to "key", "access" to "key", "client" to "secret")

        /** Words of a param name, `GITHUB_TOKEN_SECRET_NAME` / `apiKey` / `git-password`, with `api key` style pairs joined. */
        fun words(name: String): List<String> {
            val raw = name.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
            val out = ArrayList<String>()
            var i = 0
            while (i < raw.size) {
                if (i + 1 < raw.size && PAIRS[raw[i]] == raw[i + 1]) { out += raw[i] + raw[i + 1]; i += 2 } else out += raw[i++]
            }
            return out
        }

        fun looksLikeSecret(name: String): Boolean {
            val w = words(name)
            return w.isNotEmpty() && w.last() in SECRET_WORDS
        }

        private val CREDENTIALS = listOf(
            "GitHub token" to Regex("""\b(gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{50,})"""),
            "GitLab token" to Regex("""\bglpat-[A-Za-z0-9_-]{20,}"""),
            "AWS access key" to Regex("""\bAKIA[0-9A-Z]{16}\b"""),
            "Slack token" to Regex("""\bxox[abprs]-[A-Za-z0-9-]{10,}"""),
            "Google API key" to Regex("""\bAIza[0-9A-Za-z_-]{35}"""),
            "private key" to Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        )
    }
}
