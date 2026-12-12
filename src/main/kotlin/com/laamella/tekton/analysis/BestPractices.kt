package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

/**
 * Best-practice rules TKN-B001..B013 (design §7.2). PSI-free. Most rules read a Task's [Task.texts]
 * by path: `steps.N.image`, `sidecars.N.script`, `stepTemplate.securityContext.runAsUser`, ...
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
                r.taskSpec?.let { task(it, it.nameSource, standalone = false) }
                r.params.forEach { p -> p.value.strings().forEach { credential(it.text, it.source) } }
            }
            is TriggerTemplate -> r.templates.forEach { t -> t.resource?.let { resource(it) } }
            is Trigger -> r.spec.template?.spec?.let { resource(it) }
            is EventListener -> {
                r.triggers.forEach { t -> t.template?.spec?.let { resource(it) } }
                duplicatedTriggers(r)
            }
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

    // ---- TKN-B012: duplicated trigger configuration within one EventListener ----

    /** A trigger of the listener: inline, or the Trigger a `triggerRef` names (then reported at the ref). */
    private class Entry(val label: String, val spec: TriggerSpec, val at: SourceRef, val template: TriggerTemplate?, val templateAt: SourceRef?)

    private fun duplicatedTriggers(el: EventListener) {
        val entries = el.triggers.mapIndexedNotNull { i, t ->
            val ref = t.triggerRef
            val spec = if (ref == null) t else (ctx.resolver.resolve(ref, false) as? Trigger)?.spec ?: return@mapIndexedNotNull null
            val label = "'" + (ref?.name ?: t.name ?: "#${i + 1}") + "'"
            val tpl = spec.template
            val template = tpl?.spec ?: tpl?.ref?.let { ctx.resolver.resolve(Ref.Local(it, "TriggerTemplate", tpl.refSource), false) as? TriggerTemplate }
            Entry(label, spec, ref?.source ?: t.nameSource, template, if (ref != null) ref.source else tpl?.refSource)
        }
        fun weak(msg: String, at: SourceRef) = add("TKN-B012", Severity.WEAK, msg, at)
        fun others(e: Entry, all: List<Entry>) = all.filter { it !== e }.joinToString(", ") { it.label }

        // Identical inline bindings.
        entries.filter { e -> e.spec.bindings.any { it.ref == null } }
            .groupBy { e -> e.spec.bindings.filter { it.ref == null }.map { it.canon }.sorted() }
            .values.filter { it.size > 1 }.forEach { same ->
                same.forEach { e ->
                    val at = if (e.spec.triggerRef == null) e.spec.bindings.first { it.ref == null }.source else e.at
                    weak("Trigger ${e.label} has the same inline bindings as ${others(e, same)}; a shared TriggerBinding avoids the copies", at)
                }
            }
        // Identical interceptors (order matters: they run in sequence).
        entries.filter { it.spec.interceptors.isNotEmpty() }
            .groupBy { e -> e.spec.interceptors.map { it.canon } }
            .values.filter { it.size > 1 }.forEach { same ->
                same.forEach { e ->
                    val at = if (e.spec.triggerRef == null) e.spec.interceptors.first().source else e.at
                    weak("Trigger ${e.label} has the same interceptors as ${others(e, same)}; a triggerGroup can run them once for all", at)
                }
            }
        // Templates: one entry per distinct template, wherever it is used.
        val templates = entries.filter { it.template != null && it.templateAt != null }
            .distinctBy { it.template!!.source }
        for ((i, a) in templates.withIndex()) for (b in templates.drop(i + 1)) {
            val ta = a.template!!
            val tb = b.template!!
            val diff = scalarDiff(ta.texts, tb.texts)
            val name = { e: Entry -> e.spec.template?.ref?.let { "'$it'" } ?: "of trigger ${e.label}" }
            if (diff != null && diff.size <= 2 && ta.texts.size >= 3) {
                fun what(x: TriggerTemplate, y: TriggerTemplate) = if (diff.isEmpty()) "is identical to" else "differs only in " +
                    diff.joinToString(" and ") { p -> "$p ('${x.texts.first { it.path == p }.text}' vs '${y.texts.first { it.path == p }.text}')" } + " from"
                weak("TriggerTemplate ${name(a)} ${what(ta, tb)} ${name(b)}; one template with params could serve both", a.templateAt!!)
                weak("TriggerTemplate ${name(b)} ${what(tb, ta)} ${name(a)}; one template with params could serve both", b.templateAt!!)
                continue
            }
            runFields(ta, tb).forEach { field ->
                weak("PipelineRuns in TriggerTemplates ${name(a)} and ${name(b)} repeat the same $field; Pipeline param defaults or kustomize can hold it once", a.templateAt!!)
                weak("PipelineRuns in TriggerTemplates ${name(b)} and ${name(a)} repeat the same $field; Pipeline param defaults or kustomize can hold it once", b.templateAt!!)
            }
        }
    }

    /** Paths whose scalar differs, or null when the two have different shapes. Key order is ignored. */
    private fun scalarDiff(a: List<Text>, b: List<Text>): List<String>? {
        val ma = a.associate { it.path to it.text }
        val mb = b.associate { it.path to it.text }
        if (ma.keys != mb.keys) return null
        return ma.keys.filter { ma[it] != mb[it] }.sorted()
    }

    /** PipelineRun fields that two templates' runs share: taskRunTemplate, timeouts, workspaces, ≥ 3 params. */
    private fun runFields(a: TriggerTemplate, b: TriggerTemplate): List<String> {
        fun runs(t: TriggerTemplate) = t.templates.withIndex().filter { it.value.resource is PipelineRun }
        fun part(t: TriggerTemplate, index: Int, key: String) =
            t.texts.filter { it.path.startsWith("resourcetemplates.$index.spec.$key.") }
                .map { it.path.removePrefix("resourcetemplates.$index.spec.") to it.text }.toSet()
        val found = LinkedHashSet<String>()
        for (ra in runs(a)) for (rb in runs(b)) {
            for (key in listOf("taskRunTemplate", "timeouts", "workspaces")) {
                val pa = part(a, ra.index, key)
                if (pa.isNotEmpty() && pa == part(b, rb.index, key)) found += key
            }
            fun params(r: IndexedValue<ResourceTemplate>) =
                (r.value.resource as PipelineRun).params.map { p -> p.name to p.value.strings().map { it.text } }.toSet()
            val shared = params(ra).intersect(params(rb))
            if (shared.size >= 3) found += "params (" + shared.joinToString(", ") { it.first } + ")"
        }
        return found.toList()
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
