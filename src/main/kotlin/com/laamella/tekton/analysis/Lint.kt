package com.laamella.tekton.analysis

import com.laamella.tekton.model.*

enum class Severity { ERROR, WARNING, WEAK, INFO }

/** Lint findings as graph badges. */
object Findings {
    /** Each finding goes to the node with the smallest YAML span around it; findings outside every span are dropped. */
    fun byNode(spans: Map<String, List<SourceRef>>, findings: List<Finding>): Map<String, List<Finding>> {
        val byNode = HashMap<String, MutableList<Finding>>()
        for (f in findings) {
            var best: String? = null
            var size = Int.MAX_VALUE
            for ((id, ss) in spans) for (s in ss) {
                if (s.file == f.source.file && s.startOffset <= f.source.startOffset && f.source.endOffset <= s.endOffset && s.endOffset - s.startOffset < size) {
                    best = id; size = s.endOffset - s.startOffset
                }
            }
            best?.let { byNode.getOrPut(it) { ArrayList() } += f }
        }
        return byNode
    }
}

/** One IDE inspection per category (design §7). */
enum class LintCategory { REFERENCES, PARAMS_WORKSPACES, STRUCTURE, DEPRECATED, SYNTAX, BEST_PRACTICES }

/**
 * A rule violation at [source]. When [refText] is given, it is the exact text inside [source]
 * to highlight (e.g. one `$(...)` in a long script).
 */
/** [unresolved] is set on TKN-S001 findings: the ref and whether it wants a Pipeline, for the IDE's source actions. */
data class Finding(
    val ruleId: String, val severity: Severity, val message: String, val source: SourceRef, val refText: String? = null,
    val unresolved: Pair<Ref, Boolean>? = null,
) {
    val category: LintCategory get() = Lint.categoryOf(ruleId)
}

/**
 * What the rules need from outside the linted resources: [resolver] for `taskRef`/`pipelineRef`,
 * [pipelineOf] for the pipeline a PipelineRun runs (embedded, Pipelines-as-Code, or referenced),
 * and [lenient], set for Pipelines-as-Code files, where by-name refs may be Hub tasks and Task
 * params may be propagated from the pipeline that inlines them.
 */
class LintContext(
    val resolver: TaskResolver = TaskResolver.NONE,
    val pipelineOf: (PipelineRun) -> Pipeline? = { it.effectivePipelineSpec },
    val lenient: Boolean = false,
)

/** Static definition lint, rules TKN-S001..S030 (design §7.1), and best practices TKN-B (§7.2). PSI-free. */
object Lint {
    /** As Tekton Triggers matches template params (`paramsRegexp`, trigger_template_validation.go:34). */
    val TT_PARAM = Regex("""\$\(tt\.params\.([_a-zA-Z][_a-zA-Z0-9.-]*)\)""")

    fun categoryOf(ruleId: String): LintCategory = when (ruleId) {
        "TKN-S001", "TKN-S005", "TKN-S007", "TKN-S008", "TKN-S013", "TKN-S020", "TKN-S030" -> LintCategory.REFERENCES
        "TKN-S002", "TKN-S003", "TKN-S004", "TKN-S006", "TKN-S014", "TKN-S015", "TKN-S017", "TKN-S021", "TKN-S025", "TKN-S027" -> LintCategory.PARAMS_WORKSPACES
        "TKN-S019" -> LintCategory.DEPRECATED
        "TKN-S028" -> LintCategory.SYNTAX
        else -> if (ruleId.startsWith("TKN-B")) LintCategory.BEST_PRACTICES else LintCategory.STRUCTURE
    }

    fun check(resources: List<TektonResource>, ctx: LintContext = LintContext()): List<Finding> {
        val out = ArrayList<Finding>()
        val checker = Checker(ctx, out)
        resources.forEach(checker::resource)
        val bp = BestPractices(ctx, out)
        resources.forEach(bp::resource)
        return out.distinct()
    }

    /** Kinds that have a `tekton.dev/v1` version; StepAction, CustomRun etc. are still v1beta1. */
    val V1_KINDS = setOf("Task", "Pipeline", "TaskRun", "PipelineRun")

    private val LABEL = Regex("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$")
    private val SUBDOMAIN = Regex("^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$")

    fun isDnsLabel(s: String) = s.length <= 63 && LABEL.matches(s)
    fun isDnsSubdomain(s: String) = s.length <= 253 && SUBDOMAIN.matches(s)

    private val DURATION_PART = Regex("""(\d+\.?\d*|\.\d+)(ns|us|µs|μs|ms|s|m|h)""")

    /** Go `time.ParseDuration`, in seconds (negative when signed so); null when malformed. */
    fun parseDuration(s: String): Double? {
        var t = s.trim()
        val sign = if (t.startsWith("-")) -1.0 else 1.0
        if (t.startsWith("-") || t.startsWith("+")) t = t.substring(1)
        if (t == "0") return 0.0
        var pos = 0
        var total = 0.0
        while (pos < t.length) {
            val m = DURATION_PART.matchAt(t, pos) ?: return null
            val n = m.groupValues[1].toDouble()
            total += n * when (m.groupValues[2]) {
                "h" -> 3600.0; "m" -> 60.0; "s" -> 1.0; "ms" -> 1e-3; "us", "µs", "μs" -> 1e-6; else -> 1e-9
            }
            pos = m.range.last + 1
        }
        return if (pos == 0) null else sign * total
    }
}

private class Checker(val ctx: LintContext, val out: MutableList<Finding>) {
    fun add(id: String, sev: Severity, msg: String, src: SourceRef, ref: String? = null) {
        out += Finding(id, sev, msg, src, ref)
    }

    fun resource(r: TektonResource) {
        if (r.apiVersion == "tekton.dev/v1beta1" && r.kind in Lint.V1_KINDS)
            add("TKN-S019", Severity.WARNING, "tekton.dev/v1beta1 is deprecated; use tekton.dev/v1", r.nameSource)
        // Triggers still serves v1alpha1; v1beta1 is its stored version.
        if (r.apiVersion == "triggers.tekton.dev/v1alpha1")
            add("TKN-S019", Severity.WEAK, "triggers.tekton.dev/v1beta1 is the current version of this API", r.nameSource)
        if (r.kind == "ClusterTask")
            add("TKN-S019", Severity.ERROR, CLUSTER_TASK_REMOVED, r.nameSource)
        r.pipelineResources.forEach { pipelineResources(r.apiVersion, it) }
        // Tekton's webhook caps resource names at 63 characters (validate.ObjectMetadata).
        if (r.name != "(unnamed)" && "$(" !in r.name && !(Lint.isDnsSubdomain(r.name.removeSuffix("-")) && r.name.length <= 63))
            add("TKN-S011", Severity.ERROR, "'${r.name}' is not a valid Tekton name (lowercase letters, digits, '-' and '.', max 63)", r.nameSource)
        when (r) {
            is Task -> taskBody(r, emptySet(), emptySet(), standalone = true)
            is Pipeline -> PipelineChecker(r).check()
            is PipelineRun -> run(r)
            is StepAction -> stepAction(r)
            is TaskRun -> taskRun(r)
            is TriggerTemplate -> triggerTemplate(r)
            is TriggerBinding -> dups(r.params.map { it.name to it.nameSource }, "param")
            is Trigger -> triggerSpec(r.spec)
            is EventListener -> eventListener(r)
            is OtherResource -> {}
        }
    }

    /** v1beta1 admission rejects `resources` (ErrDisallowedFields); v1 has no such field at all. */
    fun pipelineResources(apiVersion: String, src: SourceRef) {
        if (apiVersion == "tekton.dev/v1beta1") add("TKN-S019", Severity.ERROR, "PipelineResources were removed; Tekton rejects 'resources'", src)
        else add("TKN-S019", Severity.WARNING, "PipelineResources were removed; 'resources' is not a Tekton v1 field", src)
    }

    // ---- Triggers (TKN-S025..S027) ----

    /** S025 on the template's own params; S026: the runs in `resourcetemplates` get every rule. */
    fun triggerTemplate(tt: TriggerTemplate) {
        if (tt.templates.isEmpty()) add("TKN-S025", Severity.ERROR, "A TriggerTemplate needs resourcetemplates", tt.nameSource)
        for (rt in tt.templates) {
            if (rt.kind == null) add("TKN-S025", Severity.ERROR, "A resource template needs a kind", rt.source)
            else if (rt.apiVersion == null) add("TKN-S025", Severity.ERROR, "A resource template needs an apiVersion", rt.source)
            rt.resource?.let { resource(it) }
        }
        // Triggers does not reject duplicate template params; the last value wins.
        dups(tt.params.map { it.name to it.nameSource }, "param", Severity.WARNING)
        val declared = tt.params.map { it.name }.toSet()
        val used = HashSet<String>()
        for (t in tt.texts) if (t.path.startsWith("resourcetemplates")) for (m in Lint.TT_PARAM.findAll(t.text)) {
            val name = m.groupValues[1]
            used += name
            if (name !in declared)
                add("TKN-S025", Severity.ERROR, "Param '$name' is not declared in the TriggerTemplate's params", t.source, m.value)
        }
        tt.params.filter { it.name !in used }.forEach {
            add("TKN-S025", Severity.WEAK, "Template param '${it.name}' is not used in resourcetemplates", it.nameSource)
        }
    }

    /** A Trigger, TriggerBinding or TriggerTemplate by name; S027 when it is not in the project. */
    fun triggerRef(name: String, kind: String, src: SourceRef): TektonResource? {
        val ref = Ref.Local(name, kind, src)
        ctx.resolver.resolve(ref, false)?.let { ambiguous(ref, false, it); return it }
        val why = ctx.resolver.whyNot(ref, false)
        if (why == Unresolved.Pending || why == Unresolved.Ignored) return null
        // Cluster-scoped bindings are often installed once per cluster, not kept with the trigger.
        if (kind == "ClusterTriggerBinding")
            add("TKN-S027", Severity.WARNING, "ClusterTriggerBinding '$name' is not in the project; it must exist in the cluster", src)
        else add("TKN-S027", Severity.ERROR, "$kind '$name' not found in the project", src)
        return null
    }

    /** S027: bindings against the template's params. Tekton fails the trigger on a param bound twice. */
    fun triggerSpec(ts: TriggerSpec) {
        ts.triggerRef?.let { triggerRef(it.name, "Trigger", it.source); return }
        val tpl = ts.template
        val template: TriggerTemplate? = when {
            tpl == null -> { add("TKN-S027", Severity.ERROR, "A trigger needs a template", ts.nameSource); null }
            tpl.ref != null && tpl.spec != null -> { add("TKN-S027", Severity.ERROR, "A trigger template takes ref or spec, not both", tpl.source); null }
            tpl.spec != null -> tpl.spec.also { triggerTemplate(it) }
            tpl.ref != null -> triggerRef(tpl.ref, "TriggerTemplate", tpl.refSource) as? TriggerTemplate
            else -> { add("TKN-S027", Severity.ERROR, "A trigger template needs ref or spec", tpl.source); null }
        }
        val provided = ArrayList<Pair<String, SourceRef>>()
        var complete = true
        for (b in ts.bindings) when {
            b.ref != null && b.name != null -> { complete = false; add("TKN-S027", Severity.ERROR, "A binding takes ref or name/value, not both", b.source) }
            b.ref != null -> {
                val kind = b.kind ?: "TriggerBinding"
                if (kind != "TriggerBinding" && kind != "ClusterTriggerBinding") {
                    complete = false
                    add("TKN-S027", Severity.ERROR, "A binding's kind must be TriggerBinding or ClusterTriggerBinding", b.source)
                } else when (val tb = triggerRef(b.ref, kind, b.refSource)) {
                    is TriggerBinding -> tb.params.forEach { provided += it.name to b.refSource }
                    else -> complete = false
                }
            }
            b.name != null -> {
                if (b.value == null) add("TKN-S027", Severity.ERROR, "Binding '${b.name}' needs a value", b.source)
                provided += b.name to b.source
            }
            else -> { complete = false; add("TKN-S027", Severity.ERROR, "A binding needs ref, or name and value", b.source) }
        }
        provided.groupBy { it.first }.filter { it.value.size > 1 }.forEach { (n, all) ->
            all.forEach { add("TKN-S027", Severity.ERROR, "Param '$n' is bound more than once; the trigger fails", it.second) }
        }
        if (template == null || tpl == null) return
        val what = tpl.ref?.let { "TriggerTemplate '$it'" } ?: "The template"
        provided.filter { p -> template.params.none { it.name == p.first } }.forEach {
            add("TKN-S027", Severity.WARNING, "$what declares no param '${it.first}'", it.second)
        }
        if (complete) template.params.filter { d -> d.default == null && provided.none { it.first == d.name } }.forEach {
            // Triggers only logs this and creates the resource with $(tt.params.x) left in it (sink.go).
            add("TKN-S027", Severity.WARNING, "Template param '${it.name}' has no default and no binding provides it; it stays unreplaced", tpl.refSource)
        }
    }

    fun eventListener(el: EventListener) {
        el.triggers.forEach { triggerSpec(it) }
    }

    /**
     * TKN-S030: [ref] resolved to [found], but other project files define it just as well, so which one the
     * plugin uses is arbitrary. In a cluster a name is unique per kind and namespace (the API server rejects a
     * second one), so Tekton never chooses and accepts the ref: a warning.
     */
    fun ambiguous(ref: Ref, wantPipeline: Boolean, found: TektonResource) {
        val files = ctx.resolver.ambiguous(ref, wantPipeline, found)
        if (files.size < 2) return
        val what = if (wantPipeline) "Pipeline" else (ref as? Ref.Local)?.kind ?: "Task"
        add("TKN-S030", Severity.WARNING,
            "$what '${(ref as? Ref.Local)?.name}' is defined in ${files.size} files; using ${files[0]}, also in ${files.drop(1).joinToString(", ")}",
            ref.source)
    }

    /** TKN-S001 (design §6.3): error for a plain name found nowhere, warning for remote refs. */
    fun unresolved(anyRef: Ref, wantPipeline: Boolean) {
        val why = ctx.resolver.whyNot(anyRef, wantPipeline)
        if (why == Unresolved.Pending || why == Unresolved.Ignored) return
        val what = if (wantPipeline) "Pipeline" else if ((anyRef as? Ref.Local)?.kind == "StepAction") "StepAction" else "Task"
        fun s001(severity: Severity, message: String)
            { out += Finding("TKN-S001", severity, message, anyRef.source, unresolved = anyRef to wantPipeline) }
        when (anyRef) {
            is Ref.Resolver -> when (why) {
                is Unresolved.Failed -> s001(Severity.WARNING, "Cannot resolve ${anyRef.display()}: ${why.message}")
                Unresolved.NoSource -> s001(Severity.WARNING, when (anyRef.resolver) {
                    "git", "hub", "bundles", "http" -> "No task source serves ${anyRef.display()}; add one or ignore the ref"
                    else -> "No directory source has ${anyRef.display()}; add one or ignore the ref"
                })
                else -> {} // PSI-free lint without sources: nothing to say
            }
            is Ref.Local -> {
                if (why is Unresolved.Failed) return s001(Severity.WARNING, "$what '${anyRef.name}': ${why.message}")
                // A ClusterTask ref gets TKN-S019: the kind no longer exists.
                if (anyRef.kind == "ClusterTask") return
                val other = anyRef.version?.let { ctx.resolver.resolve(anyRef.copy(version = null), wantPipeline) }
                s001(if (ctx.lenient) Severity.WARNING else Severity.ERROR,
                    if (other != null) "$what '${anyRef.name}' version ${anyRef.version} not found in the project or task sources"
                    else "$what '${anyRef.name}' not found in the project or task sources")
            }
        }
    }

    // ---- StepAction scope (TKN-S021) ----

    /** What Tekton's webhook checks on a StepAction, plus S005/S010 on its params. */
    fun stepAction(sa: StepAction) {
        dups(sa.params.map { it.name to it.nameSource }, "param")
        sa.params.forEach(::objectDefault)
        paramDecls(sa.params, needProperties = true, nameFormat = true)
        dups(sa.results.map { it.name to it.nameSource }, "result", Severity.WARNING)
        if ("image" !in sa.keys) add("TKN-S021", Severity.ERROR, "A StepAction needs an image", sa.nameSource)
        if ("script" in sa.keys) sa.keys["command"]?.let { add("TKN-S021", Severity.ERROR, "A StepAction cannot have both script and command", it) }
        val params = sa.params.map { it.name }.toSet()
        for (text in sa.texts) {
            for (ref in VarRefs.find(text.text)) if (ref is VarRef.Param) when {
                text.path == "script" -> add("TKN-S021", Severity.ERROR,
                    "A StepAction script cannot use params; pass '${ref.name}' through env", text.source, ref.text)
                ref.name !in params -> add("TKN-S005", Severity.ERROR, "Param '${ref.name}' is not declared", text.source, ref.text)
            }
            nearMisses(text, params)
        }
    }

    /** TKN-S021: a step either is inline (image, script, ...) or uses a StepAction (ref, params). */
    fun steps(t: Task) {
        for (step in t.steps) {
            val ref = step.ref
            if (ref == null) {
                step.keys["params"]?.let { add("TKN-S021", Severity.ERROR, "Only a step that uses a StepAction (ref) takes params", it) }
                continue
            }
            for (k in STEP_REF_FORBIDDEN) step.keys[k]?.let {
                add("TKN-S021", Severity.ERROR, "A step with ref cannot set '$k'; the StepAction defines it", it)
            }
            when (val sa = ctx.resolver.resolve(ref, false)) {
                null -> unresolved(ref, false)
                is StepAction -> { ambiguous(ref, false, sa); stepParams(step, sa) }
                else -> {}
            }
        }
    }

    /** Tekton fails the run on missing and on extra params alike (validateStepHasStepActionParameters). */
    fun stepParams(step: Step, sa: StepAction) {
        val passed = step.params.map { it.name }.toSet()
        sa.params.filter { it.default == null && it.name !in passed }.forEach {
            add("TKN-S021", Severity.ERROR, "StepAction '${sa.name}' requires param '${it.name}', which is not passed", step.ref!!.source)
        }
        val declared = sa.params.associateBy { it.name }
        step.params.filter { it.name !in declared }.forEach {
            add("TKN-S021", Severity.ERROR, "StepAction '${sa.name}' declares no param '${it.name}'", it.nameSource)
        }
        val used = KeyUse(sa.texts.map { it.text })
        for (pv in step.params) declared[pv.name]?.let { paramValue(it, pv, used) }
    }

    // ---- Task scope ----

    /**
     * Checks a Task's own scope. [extraParams]/[extraWs] are names an embedded spec receives from
     * its pipeline without declaring them (propagation).
     */
    /** [passed]: params whose object default a TaskRun completes with the value it passes. */
    /** [extraSpecs]: typed params an embedded spec receives from its pipeline or run, for S004 on their use in steps. */
    fun taskBody(t: Task, extraParams: Set<String>, extraWs: Set<String>, standalone: Boolean, passed: Set<String> = emptySet(),
                 extraSpecs: List<ParamSpec> = emptyList()) {
        dups(t.params.map { it.name to it.nameSource }, "param")
        t.params.filter { it.name !in passed }.forEach(::objectDefault)
        paramDecls(t.params, needProperties = true, nameFormat = true)
        dups(t.workspaces.map { it.name to it.nameSource }, "workspace")
        dups(t.results.map { it.name to it.nameSource }, "result", Severity.WARNING)
        // TaskResult.Validate (result_validation.go:30).
        t.results.filter { it.name.isNotEmpty() && !RESULT_NAME.matches(it.name) }.forEach {
            add("TKN-S011", Severity.WARNING, "Result name '${it.name}' is invalid: Tekton allows letters, digits, '-', '_' and '.', " +
                "starting and ending with a letter or digit", it.nameSource)
        }
        containers(t)
        stepVariables(t, extraSpecs)
        val params = t.params.map { it.name }.toSet() + extraParams
        val ws = t.workspaces.map { it.name }.toSet() + extraWs
        // Pipelines-as-Code inlines standalone Tasks, so they receive pipeline params and workspaces.
        val paramSeverity = if (ctx.lenient && standalone) Severity.WARNING else Severity.ERROR
        for (text in t.texts) {
            // Tekton's webhook checks param refs in steps only; elsewhere an unknown one stays literal.
            val inSteps = text.path.startsWith("steps.")
            for (ref in VarRefs.find(text.text)) when (ref) {
                is VarRef.Param -> if (ref.name !in params)
                    add("TKN-S005", if (inSteps) paramSeverity else Severity.WARNING,
                        "Param '${ref.name}' is not declared" + if (inSteps) "" else "; Tekton leaves it unreplaced", text.source, ref.text)
                // Tekton never checks workspace refs: an unknown one stays literal.
                is VarRef.Workspace -> if (ref.name !in ws)
                    add("TKN-S020", Severity.WARNING, "Workspace '${ref.name}' is not declared; Tekton leaves it unreplaced", text.source, ref.text)
                else -> {}
            }
            nearMisses(text, params)
        }
        steps(t)
        for (r in t.results) {
            if (r.hasValue) continue
            val written = t.texts.any { it.text.contains("results.${r.name}.path") || it.text.contains("results/${r.name}") }
            if (!written) add("TKN-S014", Severity.WEAK, "Result '${r.name}' is never written", r.nameSource)
        }
    }

    /**
     * S004: a value passed for [decl] has the wrong type, or lacks keys of an object param. Keys
     * outside `properties` get a warning (Tekton ignores them); with no `properties`, keys that
     * [used] never references get a weak warning (skipped when [used] is null: usage unknown).
     */
    fun paramValue(decl: ParamSpec, pv: ParamValue, used: KeyUse?) {
        val given = when (val v = pv.value) {
            is Value.Str -> if (v.text.contains("$(")) null else ParamType.STRING
            is Value.Arr -> ParamType.ARRAY
            is Value.Obj -> ParamType.OBJECT
        }
        // Tekton completes a passed object with the keys of the param's default (MissingKeysObjectParamNames).
        val v0 = pv.value
        val dv = decl.default
        val merged = if (v0 is Value.Obj && dv is Value.Obj) v0.copy(entries = dv.entries + v0.entries) else v0
        if (given != null && given != decl.type)
            add("TKN-S004", Severity.ERROR, "Param '${pv.name}' is ${decl.type.name.lowercase()} but gets ${given.name.lowercase()}", pv.source)
        else missingKeys(decl, merged)?.let {
            add("TKN-S004", Severity.ERROR, "Param '${pv.name}' lacks key(s) $it", pv.source)
        }
        val v = pv.value as? Value.Obj ?: return
        if (decl.type != ParamType.OBJECT) return
        val props = decl.properties
        for ((k, s) in v.entries) when {
            props != null && k !in props ->
                add("TKN-S004", Severity.WARNING, "Key '$k' is not declared in the properties of param '${pv.name}', so it is unused", s.source)
            props == null && used != null && !used.uses(pv.name, k) ->
                add("TKN-S014", Severity.WEAK, "Key '$k' of param '${pv.name}' is never used", s.source)
        }
    }

    /** S004: an object default without every key under `properties`; admitted, but a run that passes nothing fails. */
    fun objectDefault(decl: ParamSpec) {
        val d = decl.default ?: return
        missingKeys(decl, d)?.let {
            add("TKN-S004", Severity.WARNING, "Default of param '${decl.name}' lacks key(s) $it; a run must pass them", d.source)
        }
    }

    /**
     * S004 and S011 on param declarations, as ParamSpec.ValidateType, ValidateObjectParamsHaveProperties
     * and ValidateNameFormat (task_validation.go:294-341, 113-121, 473-519). [needProperties] and
     * [nameFormat] hold for Tasks and StepActions, not for Pipelines.
     */
    fun paramDecls(params: List<ParamSpec>, needProperties: Boolean, nameFormat: Boolean) {
        for (p in params) {
            if (p.implicit) continue
            val raw = p.typeText
            if (raw != null && raw !in PARAM_TYPES) {
                add("TKN-S004", Severity.ERROR, "Param '${p.name}' has type '$raw'; Tekton allows string, array or object", p.typeSource ?: p.nameSource)
                continue
            }
            val d = p.default
            if (d != null && typeOf(d) != p.type)
                add("TKN-S004", Severity.ERROR, "Param '${p.name}' is ${p.type.name.lowercase()} but its default is ${typeOf(d).name.lowercase()}", d.source)
            if (needProperties && p.type == ParamType.OBJECT && p.properties == null)
                add("TKN-S004", Severity.ERROR, "Object param '${p.name}' needs properties", p.nameSource)
            if (!nameFormat || p.name.isEmpty()) continue
            if (p.type == ParamType.OBJECT) {
                if (!OBJECT_NAME.matches(p.name))
                    add("TKN-S011", Severity.WARNING, "Object param name '${p.name}' is invalid: Tekton allows letters, digits, '-' and '_', " +
                        "starting with a letter or '_'", p.nameSource)
                p.properties?.filter { !OBJECT_NAME.matches(it) }?.forEach {
                    add("TKN-S011", Severity.WARNING, "Key name '$it' of param '${p.name}' is invalid: Tekton allows letters, digits, '-' and '_', " +
                        "starting with a letter or '_'", p.nameSource)
                }
            } else if (!PARAM_NAME.matches(p.name))
                add("TKN-S011", Severity.WARNING, "Param name '${p.name}' is invalid: Tekton allows letters, digits, '-', '_' and '.', " +
                    "starting with a letter or '_'", p.nameSource)
        }
    }

    fun typeOf(v: Value): ParamType = when (v) {
        is Value.Str -> ParamType.STRING
        is Value.Arr -> ParamType.ARRAY
        is Value.Obj -> ParamType.OBJECT
    }

    /** TKN-S029 etc.: what Tekton's webhook checks on steps and sidecars (task_validation.go:73, 217-228; container_validation.go). */
    fun containers(t: Task) {
        if (t.steps.isEmpty()) add("TKN-S029", Severity.ERROR, "A Task needs steps", t.nameSource)
        dups(t.steps.mapNotNull { s -> s.name?.let { it to (s.keys["name"] ?: s.source) } }, "step")
        // Steps are merged with the stepTemplate before validation, so its image counts.
        val templateImage = t.texts.any { it.path == "stepTemplate.image" && it.text.isNotEmpty() }
        for (s in t.steps) {
            val name = s.name
            if (!name.isNullOrEmpty() && "$(" !in name && !Lint.isDnsLabel(name))
                add("TKN-S011", Severity.ERROR, "Step name '$name' must be a DNS label (lowercase letters, digits and '-', max 63)", s.keys["name"] ?: s.source)
            if (s.ref != null) continue
            if (s.image.isNullOrEmpty() && !templateImage)
                add("TKN-S029", Severity.ERROR, "A step needs an image (or a stepTemplate with one)", s.keys["name"] ?: s.source)
            if ("script" in s.keys) s.keys["command"]?.let { add("TKN-S029", Severity.ERROR, "A step cannot have both script and command", it) }
        }
        for (sc in t.sidecars) {
            if (sc.image.isNullOrEmpty()) add("TKN-S029", Severity.ERROR, "A sidecar needs an image", sc.keys["name"] ?: sc.source)
            if ("script" in sc.keys) sc.keys["command"]?.let { add("TKN-S029", Severity.ERROR, "A sidecar cannot have both script and command", it) }
        }
    }

    /**
     * S004 on how steps use array and object params (validateArrayUsage, validateObjectUsage,
     * task_validation.go:403-470); S007 on `$(results.x.path)` / `$(step.results.x.path)` in a
     * script (validateTaskResultsVariables, ValidateStepResultsVariables).
     */
    fun stepVariables(t: Task, extraSpecs: List<ParamSpec>) {
        val specs = (extraSpecs + t.params).associateBy { it.name }
        val results = t.results.map { it.name }.toSet()
        for (text in t.texts) {
            val m = STEP_FIELD.matchEntire(text.path) ?: continue
            val field = m.groupValues[2]
            val list = STEP_LIST_FIELD.matches(field)
            if (!list && !STEP_STRING_FIELD.matches(field)) continue
            for (r in VarRefs.find(text.text)) {
                if (r !is VarRef.Param) continue
                val decl = specs[r.name] ?: continue
                val indexed = !r.star && r.key == null && r.text.endsWith("])")
                when (decl.type) {
                    ParamType.ARRAY -> when {
                        r.key != null || indexed -> {}
                        !list -> add("TKN-S004", Severity.ERROR, "Array param '${r.name}' cannot be used in $field; " +
                            "use one item, \$(params.${r.name}[0])", text.source, r.text)
                        text.text != r.text -> add("TKN-S004", Severity.ERROR, "Array param '${r.name}' must stand alone " +
                            "in its ${field.substringBefore('.')} item to expand", text.source, r.text)
                    }
                    ParamType.OBJECT -> when {
                        r.key == null -> add("TKN-S004", Severity.ERROR, "Object param '${r.name}' cannot be used whole here; " +
                            "use a key, \$(params.${r.name}.key)", text.source, r.text)
                        decl.properties != null && r.key !in decl.properties ->
                            add("TKN-S004", Severity.ERROR, "Object param '${r.name}' has no key '${r.key}' in its properties", text.source, r.text)
                    }
                    ParamType.STRING -> {}
                }
            }
            if (field != "script") continue
            for (rm in RESULT_REF.findAll(text.text)) {
                val name = rm.groupValues[1].ifEmpty { rm.groupValues[2] }.substringBefore('.')
                if (name !in results) add("TKN-S007", Severity.ERROR, "The Task declares no result '$name'", text.source, rm.value)
            }
            // Only checked when the step declares results.
            val step = "steps.${m.groupValues[1]}."
            val stepResults = t.texts.filter { it.path.startsWith(step) && STEP_RESULT_NAME.matches(it.path) }.map { it.text }.toSet()
            if (stepResults.isEmpty()) continue
            for (rm in STEP_RESULT_REF.findAll(text.text)) {
                val name = rm.groupValues[1].ifEmpty { rm.groupValues[2] }.substringBefore('.')
                if (name !in stepResults) add("TKN-S007", Severity.ERROR, "The step declares no result '$name'", text.source, rm.value)
            }
        }
    }

    /** Keys of [decl]'s `properties` missing from [v], quoted and joined; null when none or not applicable. */
    fun missingKeys(decl: ParamSpec, v: Value): String? {
        if (decl.type != ParamType.OBJECT || v !is Value.Obj) return null
        val missing = (decl.properties ?: return null).filter { it !in v.entries }
        return if (missing.isEmpty()) null else missing.joinToString(", ") { "'$it'" }
    }

    /** Which object param keys some texts reference; a keyless or `[*]` reference uses every key. */
    class KeyUse(texts: List<String>) {
        private val refs = texts.flatMap { VarRefs.find(it) }.filterIsInstance<VarRef.Param>()
        private val whole = refs.filter { it.key == null }.map { it.name }.toSet()
        private val keys = refs.mapNotNull { r -> r.key?.let { r.name to it } }.toSet()
        fun uses(param: String, key: String) = param in whole || (param to key) in keys
    }

    /** [flagged]: `$(...)` texts already reported as errors, so no near-miss hint repeats them. */
    fun nearMisses(text: Text, params: Set<String>, flagged: Set<String> = emptySet()) {
        for (n in VarRefs.nearMisses(text.text, params, isScript = text.key == "script")) if (n.text !in flagged)
            add("TKN-S028", if (n.weak) Severity.WEAK else Severity.WARNING, n.message, text.source, n.text)
    }

    /** S010 is an error where Tekton rejects duplicates (tasks, params, workspaces); results and template params pass. */
    fun dups(items: List<Pair<String, SourceRef>>, what: String, severity: Severity = Severity.ERROR) {
        items.groupBy { it.first }.filter { it.key.isNotEmpty() && it.value.size > 1 }.forEach { (name, all) ->
            all.drop(1).forEach { add("TKN-S010", severity, "Duplicate $what '$name'", it.second) }
        }
    }

    // ---- PipelineRun ----

    fun run(r: PipelineRun) {
        // pipelinerun_validation.go:77-83.
        if ((r.pipelineRef == null) == (r.pipelineSpec == null))
            add("TKN-S012", Severity.ERROR, if (r.pipelineRef == null) "A PipelineRun needs pipelineRef or pipelineSpec"
                else "A PipelineRun takes pipelineRef or pipelineSpec, not both", r.nameSource)
        // param_types.go validateNoDuplicateNames, pipelinerun_validation.go:129-138.
        dups(r.params.map { it.name to it.nameSource }, "param")
        dups(r.workspaces.map { it.name to it.nameSource }, "workspace")
        val p = ctx.pipelineOf(r)
        val ref = r.pipelineRef as? Ref.Local
        // A name built from trigger params ($(tt.params.x)) is only known when the trigger fires.
        if (p == null && r.pipelineSpec == null && ref != null && "$(" !in ref.name)
            add("TKN-S001", if (ctx.lenient) Severity.WARNING else Severity.ERROR, "Pipeline '${ref.name}' not found in the project or task sources", ref.source)
        if (p != null) {
            p.params.filter { d -> d.default == null && r.params.none { it.name == d.name } }.forEach {
                add("TKN-S015", Severity.ERROR, "PipelineRun does not pass required param '${it.name}'", r.nameSource)
            }
            p.workspaces.filter { w -> !w.optional && r.workspaces.none { it.name == w.name } }.forEach {
                add("TKN-S015", Severity.ERROR, "PipelineRun does not bind workspace '${it.name}'", r.nameSource)
            }
            r.workspaces.filter { b -> p.workspaces.none { it.name == b.name } }.forEach {
                add("TKN-S015", Severity.WARNING, "Pipeline '${p.name}' declares no workspace '${it.name}'", it.nameSource)
            }
            val declared = p.params.filter { !it.implicit }.associateBy { it.name }
            val used = if (p.allTasks.any { it.target is TaskTarget.InlinePipeline }) null else KeyUse(
                p.allTasks.flatMap { pt -> pt.texts + ((pt.target as? TaskTarget.InlineTask)?.spec?.texts ?: emptyList()) }.map { it.text } +
                    p.results.flatMap { res -> res.value.strings().map { it.text } })
            for (pv in r.params) declared[pv.name]?.let { paramValue(it, pv, used) }
            if (r.pipelineSpec != null) PipelineChecker(p).check()
        }
        timeouts(r)
    }

    /** Like [run]: an embedded taskSpec receives the run's params and workspaces without declaring them. */
    fun taskRun(r: TaskRun) {
        // A TaskRun runs a ClusterTask or else a Task, whatever the kind's spelling (`kind: task`).
        val ref = (r.taskRef as? Ref.Local)?.let { if (it.kind == "ClusterTask") it else it.copy(kind = "Task") } ?: r.taskRef
        if ((ref as? Ref.Local)?.kind == "ClusterTask") add("TKN-S019", Severity.ERROR, CLUSTER_TASK_REMOVED, ref.source)
        // taskrun_validation.go:76-82, 314-331.
        if ((r.taskRef == null) == (r.taskSpec == null))
            add("TKN-S012", Severity.ERROR, if (r.taskRef == null) "A TaskRun needs taskRef or taskSpec"
                else "A TaskRun takes taskRef or taskSpec, not both", r.nameSource)
        dups(r.params.map { it.name to it.nameSource }, "param")
        dups(r.workspaces.map { it.name to it.nameSource }, "workspace")
        val t = r.taskSpec ?: ref?.let { ctx.resolver.resolve(it, false) as? Task }
        if (t == null) {
            if (ref != null && !(ref is Ref.Local && "$(" in ref.name)) unresolved(ref, false)
            return
        }
        if (ref != null && r.taskSpec == null) ambiguous(ref, false, t)
        val passed = r.params.map { it.name }.toSet()
        val typed = r.params.map { ParamSpec(it.name, typeOf(it.value), it.value, null, it.source, it.nameSource, implicit = true) }
        if (r.taskSpec != null) taskBody(t, passed, r.workspaces.map { it.name }.toSet(), standalone = false, passed = passed, extraSpecs = typed)
        // A referenced Task fails its run on a binding it does not declare (workspace/validate.go:59).
        else r.workspaces.filter { b -> t.workspaces.none { it.name == b.name } }.forEach {
            add("TKN-S015", Severity.ERROR, "Task '${t.name}' declares no workspace '${it.name}'", it.nameSource)
        }
        t.params.filter { d -> d.default == null && r.params.none { it.name == d.name } }.forEach {
            add("TKN-S015", Severity.ERROR, "TaskRun does not pass required param '${it.name}'", r.nameSource)
        }
        t.workspaces.filter { w -> !w.optional && r.workspaces.none { it.name == w.name } }.forEach {
            add("TKN-S015", Severity.ERROR, "TaskRun does not bind workspace '${it.name}'", r.nameSource)
        }
        val declared = t.params.associateBy { it.name }
        val used = KeyUse(t.texts.map { it.text })
        for (pv in r.params) declared[pv.name]?.let { paramValue(it, pv, used) }
    }

    /** As pipelinerun_validation.go: an unset pipeline timeout defaults to 1h; "0" means no timeout. */
    fun timeouts(r: PipelineRun) {
        fun d(k: String): Double? = r.timeouts[k]?.let { t ->
            when (val v = Lint.parseDuration(t.text)) {
                null -> { add("TKN-S018", Severity.ERROR, "'${t.text}' is not a duration (e.g. 1h30m)", t.source); null }
                else -> if (v < 0) { add("TKN-S018", Severity.ERROR, "Timeout '${t.text}' must not be negative", t.source); null } else v
            }
        }
        val pipe = d("pipeline")
        val tasks = d("tasks")
        val fin = d("finally")
        if (tasks == null && fin == null) return
        val limit = pipe ?: 3600.0
        val what = if (pipe == null) "the default pipeline timeout (1h)" else "the pipeline timeout"
        for ((k, v) in listOf("tasks" to tasks, "finally" to fin)) {
            val src = r.timeouts[k]?.source ?: continue
            when {
                v == null || limit == 0.0 -> {}
                v == 0.0 -> add("TKN-S018", Severity.ERROR, "timeouts.$k: no timeout is not allowed when $what is set", src)
                v > limit -> add("TKN-S018", Severity.ERROR, "timeouts.$k exceeds $what", src)
            }
        }
        // Tekton checks the sum even when the pipeline has no timeout.
        if (tasks != null && fin != null && tasks + fin > limit) {
            val at = r.timeouts["tasks"] ?: return
            add("TKN-S018", Severity.ERROR, "timeouts: tasks + finally exceed $what", at.source)
        }
    }

    // ---- Pipeline scope ----

    /** [extraParams]/[extraWs]: what an embedded `pipelineSpec` receives from its parent without declaring it. */
    inner class PipelineChecker(val p: Pipeline, extraParams: Set<String> = emptySet(), extraWs: Set<String> = emptySet()) {
        val params = p.params.map { it.name }.toSet() + extraParams
        val ws = p.workspaces.map { it.name }.toSet() + extraWs
        val byName = p.allTasks.associateBy { it.name }
        val finallyNames = p.finally.map { it.name }.toSet()
        private val resolved = HashMap<String, TektonResource?>()

        fun target(pt: PipelineTask): TektonResource? = resolved.getOrPut(pt.name) {
            when (val t = pt.target) {
                is TaskTarget.TaskByRef -> ctx.resolver.resolve(t.ref, false)
                is TaskTarget.PipelineByRef -> ctx.resolver.resolve(t.ref, true)
                is TaskTarget.InlineTask -> t.spec
                is TaskTarget.InlinePipeline -> t.spec
                else -> null
            }
        }

        private val MATRIX_INCLUDE_NAME = Regex("""matrix\.include\.\d+\.name""")

        fun inlineTexts(pt: PipelineTask) = (pt.target as? TaskTarget.InlineTask)?.spec?.texts ?: emptyList()

        fun check() {
            dups(p.allTasks.map { it.name to it.nameSource }, "task")
            dups(p.params.filter { !it.implicit }.map { it.name to it.nameSource }, "param")
            p.params.filter { !it.implicit }.forEach(::objectDefault)
            paramDecls(p.params, needProperties = false, nameFormat = false)
            // pipeline_validation.go:796-801 (finally without tasks), :78-79 (an empty spec).
            if (p.finally.isNotEmpty() && p.tasks.isEmpty())
                add("TKN-S029", Severity.ERROR, "A Pipeline with finally tasks needs tasks", p.nameSource)
            else if (p.tasks.isEmpty() && p.params.none { !it.implicit } && p.workspaces.none { !it.implicit } && p.results.isEmpty() && p.description == null)
                add("TKN-S029", Severity.ERROR, "A Pipeline spec cannot be empty", p.nameSource)
            dups(p.workspaces.filter { !it.implicit }.map { it.name to it.nameSource }, "workspace")
            p.allTasks.forEach(::task)
            results()
            cycles()
            unused()
        }

        fun task(pt: PipelineTask) {
            val isFinally = pt.name in finallyNames
            if (pt.name.isNotEmpty() && !Lint.isDnsLabel(pt.name))
                add("TKN-S011", Severity.ERROR, "Task name '${pt.name}' must be a DNS label (lowercase letters, digits and '-', max 63)", pt.nameSource)
            if (pt.targetKeys.size != 1)
                add("TKN-S012", Severity.ERROR, "A pipeline task needs exactly one of taskRef, taskSpec, pipelineRef, pipelineSpec" +
                    (if (pt.targetKeys.isEmpty()) "" else " (has ${pt.targetKeys.joinToString()})"), pt.nameSource)
            pt.pipelineResources.forEach { pipelineResources(p.apiVersion, it) }
            // pipeline_validation.go:485 (params), :272-276 (workspace bindings).
            dups(pt.params.map { it.name to it.nameSource }, "param")
            dups(pt.workspaces.map { it.name to it.nameSource }, "workspace binding")
            val anyRef = (pt.target as? TaskTarget.TaskByRef)?.ref ?: (pt.target as? TaskTarget.PipelineByRef)?.ref
            val ref = anyRef as? Ref.Local
            if (ref?.kind == "ClusterTask")
                add("TKN-S019", Severity.ERROR, CLUSTER_TASK_REMOVED, ref.source)
            val target = target(pt)
            if (anyRef != null && target == null) unresolved(anyRef, pt.target is TaskTarget.PipelineByRef)
            if (anyRef != null && target != null) ambiguous(anyRef, pt.target is TaskTarget.PipelineByRef, target)
            (pt.target as? TaskTarget.Custom)?.let(::custom)
            runAfter(pt, isFinally)
            whens(pt)
            matrix(pt)
            val embedded = pt.target is TaskTarget.InlineTask || pt.target is TaskTarget.InlinePipeline
            when (target) {
                is Task -> paramsAndWorkspaces(pt, if (embedded) "The task spec" else "Task '${target.name}'",
                    target.params, target.workspaces, KeyUse(target.texts.map { it.text }), embedded)
                is Pipeline -> {
                    paramsAndWorkspaces(pt, if (embedded) "The pipeline spec" else "Pipeline '${target.name}'",
                        target.params.filter { !it.implicit }, target.workspaces.filter { !it.implicit }, null, embedded)
                    // TKN-S023: Tekton rejects pipelineRef/pipelineSpec unless enable-api-fields is alpha.
                    add("TKN-S023", Severity.WARNING, PIP_ALPHA, pt.nameSource)
                    if (pt.target is TaskTarget.PipelineByRef) pipelineCycle(pt, target)
                }
                else -> if (pt.target is TaskTarget.PipelineByRef || pt.target is TaskTarget.InlinePipeline)
                    add("TKN-S023", Severity.WARNING, PIP_ALPHA, pt.nameSource)
            }
            pt.workspaces.forEach { b ->
                if (b.workspace != null && b.workspace !in ws)
                    add("TKN-S006", Severity.ERROR, "No pipeline workspace '${b.workspace}'", b.source)
            }
            // Matrix and task params may be used in the displayName and in matrix.include names.
            val matrixNames = ((pt.matrix?.params ?: emptyList()) + (pt.matrix?.include ?: emptyList()) + pt.params).map { it.name }.toSet()
            val targetWs = (target as? Task)?.workspaces?.map { it.name }?.toSet()
            for (text in pt.texts) {
                val flagged = variablePrefixes(text)
                val inDisplay = text.path == "displayName" || MATRIX_INCLUDE_NAME.matches(text.path)
                for (r in VarRefs.find(text.text)) when {
                    r is VarRef.Param && inDisplay && r.name in matrixNames -> {}
                    // `$(workspaces.w.path)` in a pipeline task is passed on as is and substituted by
                    // the Task, so it names the Task's workspace (unknown when the Task is unresolved).
                    r is VarRef.Workspace && r.attr != "bound" && text.path.startsWith("params.") ->
                        if (targetWs != null && r.name !in targetWs && r.name !in ws)
                            add("TKN-S020", Severity.WARNING, "Workspace '${r.name}' is declared neither by the task nor the pipeline; Tekton leaves it unreplaced", text.source, r.text)
                    else -> pipelineRef(r, text.source, pt, inResults = false, checked = PIPELINE_CHECKED.matches(text.path))
                }
                nearMisses(text, params, flagged)
            }
            (pt.target as? TaskTarget.InlineTask)?.spec?.let { spec ->
                val passed = pt.params.map { it.name } + (pt.matrix?.params ?: emptyList()).map { it.name } +
                    (pt.matrix?.include ?: emptyList()).map { it.name }
                taskBody(spec, params + passed, ws + pt.workspaces.map { it.name }, standalone = false, extraSpecs = p.params)
                for (text in spec.texts) for (r in VarRefs.find(text.text))
                    if (r is VarRef.TaskResult || r is VarRef.TaskStatus) pipelineRef(r, text.source, pt, inResults = false)
            }
            // An embedded pipelineSpec is checked like a Pipeline, receiving the parent's params and workspaces.
            (pt.target as? TaskTarget.InlinePipeline)?.spec?.let { spec ->
                PipelineChecker(spec, params + pt.params.map { it.name }, ws + pt.workspaces.map { it.name }).check()
            }
        }

        /** TKN-S024 (PipelineTask.validateCustomTask). */
        fun custom(c: TaskTarget.Custom) {
            val where = if (c.inline) "taskSpec" else "taskRef"
            when {
                c.kind.isEmpty() -> add("TKN-S024", Severity.ERROR, "A custom task $where needs a kind", c.source)
                c.apiVersion.isEmpty() -> add("TKN-S024", Severity.ERROR,
                    "Kind '${c.kind}' is not Task, so this is a custom task, which needs an apiVersion", c.source)
                !API_VERSION.matches(c.apiVersion) -> add("TKN-S024", Severity.ERROR,
                    "apiVersion '${c.apiVersion}' must have the form group/version", c.source)
                else -> add("TKN-S024", Severity.INFO,
                    "Custom task ${c.apiVersion} ${c.kind}: runs as a CustomRun; its params and results are not checked", c.source)
            }
        }

        /** TKN-S022: [child], run by [pt], runs this pipeline again, directly or further down. */
        fun pipelineCycle(pt: PipelineTask, child: Pipeline) {
            fun key(q: Pipeline) = "${q.source.file}#${q.name}"
            val seen = HashSet<String>()
            fun walk(q: Pipeline, path: List<String>): List<String>? {
                if (key(q) == key(p)) return path
                if (!seen.add(key(q))) return null
                for (c in q.allTasks) {
                    val next = when (val t = c.target) {
                        is TaskTarget.PipelineByRef -> ctx.resolver.resolve(t.ref, true) as? Pipeline
                        is TaskTarget.InlinePipeline -> t.spec
                        else -> null
                    } ?: continue
                    walk(next, path + next.name)?.let { return it }
                }
                return null
            }
            walk(child, listOf(p.name, child.name))?.let {
                add("TKN-S022", Severity.ERROR, "Pipelines form a cycle: ${it.joinToString(" → ")}",
                    ((pt.target as TaskTarget.PipelineByRef).ref).source)
            }
        }

        fun runAfter(pt: PipelineTask, isFinally: Boolean) {
            pt.runAfter.forEachIndexed { i, n ->
                val src = pt.runAfterSources.getOrElse(i) { pt.nameSource }
                when {
                    isFinally -> add("TKN-S008", Severity.ERROR, "Finally tasks cannot use runAfter", src)
                    n == pt.name -> add("TKN-S008", Severity.ERROR, "A task cannot run after itself", src)
                    n in finallyNames -> add("TKN-S008", Severity.ERROR, "Cannot run after finally task '$n'", src)
                    n !in byName -> add("TKN-S008", Severity.ERROR, "No pipeline task '$n'", src)
                }
            }
        }

        /**
         * TKN-S028 as Tekton's validateVarSubstitutionExpressions: in pipeline task params, when
         * expressions and matrix params, every `$(...)` must start with a known prefix. Returns the
         * texts reported.
         */
        fun variablePrefixes(text: Text): Set<String> {
            if (!PIPELINE_CHECKED.matches(text.path) || text.path.endsWith(".cel")) return emptySet()
            val out = HashSet<String>()
            for (m in VAR_SUBSTITUTION.findAll(text.text)) {
                val f = m.value.removePrefix("$(").removeSuffix(")").split(".", limit = 3)
                val two = if (f.size > 1) f[0] + "." + f[1] else null
                val ok = f[0] in VALID_PREFIXES || (two != null && two in VALID_PREFIXES && (two != "tt.params" || (f.size > 2 && f[2].isNotEmpty())))
                if (ok) continue
                out += m.value
                add("TKN-S028", Severity.ERROR, "Invalid variable reference '${m.value}': it must start with params, tasks, finally, " +
                    "context, workspaces, results or tt.params (a shell variable is written \${VAR})", text.source, m.value)
            }
            return out
        }

        fun whens(pt: PipelineTask) {
            for (w in pt.whenExprs) {
                if (w.cel != null) {
                    if (w.input.isNotEmpty() || w.operator.isNotEmpty() || w.values.isNotEmpty())
                        add("TKN-S016", Severity.ERROR, "A when expression with cel cannot also have input, operator or values", w.source)
                    // when_validation.go: rejected unless the feature flag is on (default off).
                    else add("TKN-S016", Severity.WARNING, "cel in a when expression needs the enable-cel-in-whenexpression feature flag", w.source)
                } else {
                    // An empty input is fine (when_validation.go rejects only an expression with nothing set).
                    val problems = listOfNotNull(
                        "operator must be 'in' or 'notin'".takeIf { w.operator != "in" && w.operator != "notin" },
                        "values must not be empty".takeIf { w.values.isEmpty() },
                    )
                    if (problems.isNotEmpty()) add("TKN-S016", Severity.ERROR, "Malformed when expression: ${problems.joinToString("; ")}", w.source)
                }
            }
        }

        fun matrix(pt: PipelineTask) {
            val m = pt.matrix ?: return
            val passed = pt.params.map { it.name }.toSet()
            // validateParameterInOneOfMatrixOrParams: matrix.include params count too.
            for (ip in m.include) if (ip.name in passed)
                add("TKN-S017", Severity.ERROR, "Param '${ip.name}' is in both params and matrix.include", ip.nameSource)
            for (mp in m.params) {
                if (mp.name in passed) add("TKN-S017", Severity.ERROR, "Param '${mp.name}' is in both params and matrix", mp.nameSource)
                val v = mp.value
                if (v is Value.Obj || (v is Value.Str && !v.text.contains("$(")))
                    add("TKN-S017", Severity.ERROR, "Matrix param '${mp.name}' must be an array", mp.source)
            }
        }

        /**
         * S002-S004, S006 for what [pt] runs: a Task, or a child Pipeline. [used] says which object
         * param keys the target reads (null: unknown, skip that check).
         */
        fun paramsAndWorkspaces(pt: PipelineTask, what: String, tParams: List<ParamSpec>, tWorkspaces: List<WorkspaceDecl>, used: KeyUse?, embedded: Boolean) {
            val matrixParams = (pt.matrix?.params ?: emptyList()) + (pt.matrix?.include ?: emptyList())
            val supplied = (pt.params + matrixParams).map { it.name }.toSet() + (if (embedded) params else emptySet())
            tParams.filter { it.default == null && it.name !in supplied }.forEach {
                add("TKN-S002", Severity.ERROR, "$what requires param '${it.name}', which is not passed", pt.nameSource)
            }
            val declared = tParams.associateBy { it.name }
            if (!embedded) (pt.params + matrixParams).filter { it.name !in declared }.forEach {
                add("TKN-S003", Severity.WARNING, "$what declares no param '${it.name}'", it.nameSource)
            }
            for (pv in pt.params) declared[pv.name]?.let { paramValue(it, pv, used) }
            val bound = pt.workspaces.map { it.name }.toSet()
            tWorkspaces.filter { !it.optional && it.name !in bound && !(embedded && it.name in ws) }.forEach {
                add("TKN-S006", Severity.ERROR, "$what needs workspace '${it.name}', which is not bound", pt.nameSource)
            }
            // A Task fails its TaskRun on an undeclared binding (workspace.ValidateBindings).
            val sev = if (pt.target is TaskTarget.TaskByRef) Severity.ERROR else Severity.WARNING
            if (!embedded) pt.workspaces.filter { b -> tWorkspaces.none { it.name == b.name } }.forEach {
                add("TKN-S006", sev, "$what declares no workspace '${it.name}'", it.nameSource)
            }
        }

        /** A ref in pipeline scope: in a pipeline task ([from]) or a pipeline result. */
        /** [checked]: Tekton validates param refs here (pipeline task params, matrix, when; pipeline results). */
        fun pipelineRef(r: VarRef, src: SourceRef, from: PipelineTask?, inResults: Boolean, resultRule: String = "TKN-S007", checked: Boolean = true) {
            when (r) {
                is VarRef.Param -> if (r.name !in params)
                    add("TKN-S005", if (checked) Severity.ERROR else Severity.WARNING,
                        "Pipeline param '${r.name}' is not declared" + if (checked) "" else "; Tekton leaves it unreplaced", src, r.text)
                is VarRef.Workspace -> if (r.name !in ws)
                    add("TKN-S020", Severity.WARNING, "Pipeline workspace '${r.name}' is not declared; Tekton leaves it unreplaced", src, r.text)
                is VarRef.TaskStatus -> {
                    if (r.task != null && r.task !in byName)
                        add("TKN-S007", Severity.ERROR, "No pipeline task '${r.task}'", src, r.text)
                    // Only tasks (not finally tasks) have a status to read (pipeline_validation.go).
                    else if (r.task != null && r.task in finallyNames)
                        add("TKN-S007", Severity.ERROR, "Finally task '${r.task}' has no status to read; only tasks do", src, r.text)
                    else if (from != null && from.name !in finallyNames)
                        add("TKN-S007", Severity.ERROR, "Task status is only available in finally tasks", src, r.text)
                }
                is VarRef.TaskResult -> taskResult(r, src, from, inResults, resultRule)
                else -> {}
            }
        }

        fun taskResult(r: VarRef.TaskResult, src: SourceRef, from: PipelineTask?, inResults: Boolean, rule: String) {
            val target = byName[r.task] ?: return add(rule, Severity.ERROR, "No pipeline task '${r.task}'", src, r.text)
            val toFinally = r.task in finallyNames
            val viaFinally = r.text.startsWith("$(finally.")
            when {
                from != null && target === from -> return add(rule, Severity.ERROR, "A task cannot use its own result", src, r.text)
                viaFinally && !(inResults && toFinally) ->
                    return add(rule, Severity.ERROR, "\$(finally.…) refers to finally task results from pipeline results only", src, r.text)
                toFinally && !inResults ->
                    return add(rule, Severity.ERROR, "Results of finally task '${r.task}' can only be used in pipeline results", src, r.text)
                toFinally && !viaFinally ->
                    return add(rule, Severity.ERROR, "Use \$(finally.${r.task}.results.${r.result}) for a finally task", src, r.text)
            }
            when (val t = target(target)) {
                is Task -> if (t.results.none { it.name == r.result })
                    add(rule, Severity.ERROR, "Task '${t.name}' has no result '${r.result}'", src, r.text)
                is Pipeline -> add(rule, Severity.ERROR, "Results of a task that runs a Pipeline cannot be referenced", src, r.text)
                else -> {}
            }
        }

        fun results() {
            dups(p.results.map { it.name to it.source }, "result", Severity.WARNING)
            for (res in p.results) {
                val strings = res.value.strings()
                val refs = strings.flatMap { s -> VarRefs.find(s.text).map { s to it } }
                if (strings.all { it.text.isBlank() })
                    add("TKN-S013", Severity.ERROR, "Pipeline result '${res.name}' has no value", res.source)
                else if (refs.none { it.second is VarRef.TaskResult })
                    add("TKN-S013", Severity.ERROR, "Pipeline result '${res.name}' must reference a task result", res.source)
                for ((s, r) in refs) pipelineRef(r, s.source, null, inResults = true, resultRule = "TKN-S013")
            }
        }

        /** Tasks a non-finally task depends on: runAfter and result refs. */
        fun deps(pt: PipelineTask): Set<String> {
            val texts = pt.texts + inlineTexts(pt)
            val refs = texts.flatMap { VarRefs.find(it.text) }.filterIsInstance<VarRef.TaskResult>().map { it.task }
            return (pt.runAfter + refs).filter { it != pt.name && it in byName && it !in finallyNames }.toSet()
        }

        fun cycles() {
            val deps = p.tasks.associate { it.name to deps(it) }
            val state = HashMap<String, Int>()
            val stack = ArrayList<String>()
            val inCycle = LinkedHashMap<String, List<String>>()
            fun dfs(n: String) {
                state[n] = 1; stack += n
                for (d in deps[n] ?: emptySet()) when (state[d]) {
                    null -> dfs(d)
                    1 -> stack.subList(stack.indexOf(d), stack.size).toList().let { c -> c.forEach { inCycle.putIfAbsent(it, c) } }
                }
                stack.removeAt(stack.size - 1); state[n] = 2
            }
            p.tasks.forEach { if (state[it.name] == null) dfs(it.name) }
            for ((name, cycle) in inCycle) {
                val path = (cycle.reversed() + cycle.last()).joinToString(" → ")
                add("TKN-S009", Severity.ERROR, "Tasks form a cycle: $path", byName[name]!!.nameSource)
            }
        }

        fun unused() {
            if (p.allTasks.any { it.target is TaskTarget.InlinePipeline }) return
            val texts = p.allTasks.flatMap { it.texts + inlineTexts(it) }.map { it.text } +
                p.results.flatMap { r -> r.value.strings().map { it.text } }
            val refs = texts.flatMap { VarRefs.find(it) }
            val usedParams = refs.filterIsInstance<VarRef.Param>().map { it.name }.toSet()
            p.params.filter { !it.implicit && it.name !in usedParams }.forEach {
                add("TKN-S014", Severity.WEAK, "Pipeline param '${it.name}' is never used", it.nameSource)
            }
            val usedWs = refs.filterIsInstance<VarRef.Workspace>().map { it.name }.toSet() +
                p.allTasks.flatMap { pt -> pt.workspaces.mapNotNull { it.workspace } } +
                p.allTasks.mapNotNull { (it.target as? TaskTarget.InlineTask)?.spec }.flatMap { s -> s.workspaces.map { it.name } }
            p.workspaces.filter { !it.implicit && it.name !in usedWs }.forEach {
                add("TKN-S014", Severity.WEAK, "Pipeline workspace '${it.name}' is never used", it.nameSource)
            }
        }
    }

    companion object {
        /** Step fields a StepAction defines, so a step with `ref` may not set them (container_validation.go). */
        val API_VERSION = Regex("[^/]+/[^/]+")

        const val CLUSTER_TASK_REMOVED = "ClusterTask was removed from Tekton Pipelines; use a Task with the cluster resolver"
        const val PIP_ALPHA = "Pipelines-in-Pipelines needs the enable-api-fields: alpha feature flag (default: beta, which rejects it)"

        /** Where Tekton's webhook validates `$(...)` in a pipeline task. */
        val PIPELINE_CHECKED = Regex("""(params|when|matrix\.params|matrix\.include\.\d+\.params)\..*""")
        /** resultref.go variableSubstitutionFormat. */
        val VAR_SUBSTITUTION = Regex("""\$\([_a-zA-Z0-9.-]+(\.[_a-zA-Z0-9.-]+)*(\[([0-9]+|\*)])?\)""")
        val VALID_PREFIXES = setOf("params", "tasks", "finally", "context", "workspaces", "results", "tt.params")

        val PARAM_TYPES = setOf("string", "array", "object")
        /** task_validation.go:40-44, resultref.go:51. */
        val PARAM_NAME = Regex("^[_a-zA-Z][_a-zA-Z0-9.-]*$")
        val OBJECT_NAME = Regex("^[_a-zA-Z][_a-zA-Z0-9-]*$")
        val RESULT_NAME = Regex("^([A-Za-z0-9][-A-Za-z0-9_.]*)?[A-Za-z0-9]$")

        /** A step field: `steps.<i>.<field>`. Tekton checks array and object param use in these. */
        val STEP_FIELD = Regex("""steps\.(\d+)\.(.+)""")
        val STEP_STRING_FIELD = Regex("""name|image|workingDir|script|env\.\d+\.value|volumeMounts\.\d+\.(name|mountPath|subPath)""")
        val STEP_LIST_FIELD = Regex("""(command|args)\.\d+""")
        val STEP_RESULT_NAME = Regex("""steps\.\d+\.results\.\d+\.name""")
        /** substitution.braceMatchingRegex with the prefix `results` / `step.results`. */
        val RESULT_REF = Regex("""\$\(results(?:\.([^)]*?)|\[["']([^"']*)["']])\)""")
        val STEP_RESULT_REF = Regex("""\$\(step\.results(?:\.([^)]*?)|\[["']([^"']*)["']])\)""")

        val STEP_REF_FORBIDDEN = listOf("image", "command", "args", "script", "workingDir", "env", "volumeMounts", "results")
    }
}
