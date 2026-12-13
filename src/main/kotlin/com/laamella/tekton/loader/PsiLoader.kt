package com.laamella.tekton.loader

import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.laamella.tekton.model.*
import org.jetbrains.yaml.psi.*

/** A Tekton resource together with the YAML document it came from. */
data class LoadedResource(val resource: TektonResource, val document: YAMLDocument)

/** Converts YAML PSI into the [com.laamella.tekton.model] (design §5.2). Read action required. */
object PsiLoader {

    fun isTektonApiVersion(apiVersion: String?): Boolean =
        apiVersion != null && (apiVersion.startsWith("tekton.dev/") || apiVersion.startsWith("triggers.tekton.dev/"))

    /** All Tekton resources in [file], cached until the file changes. */
    fun load(file: YAMLFile): List<LoadedResource> =
        CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(loadUncached(file), file)
        }

    fun loadUncached(file: YAMLFile): List<LoadedResource> {
        val path = file.virtualFile?.url ?: file.name
        return file.documents.mapNotNull { doc ->
            val top = doc.topLevelValue as? YAMLMapping ?: return@mapNotNull null
            Converter(path).resource(top)?.let { LoadedResource(it, doc) }
        }
    }

    /** Cheap check used by the index and the structure view: apiVersion and kind of a document. */
    fun header(doc: YAMLDocument): Pair<String, String>? {
        val top = doc.topLevelValue as? YAMLMapping ?: return null
        val api = top.str("apiVersion") ?: return null
        if (!isTektonApiVersion(api)) return null
        return api to (top.str("kind") ?: return null)
    }

    fun nameOf(doc: YAMLDocument): String? =
        ((doc.topLevelValue as? YAMLMapping)?.map("metadata"))?.let { it.str("name") ?: it.str("generateName") }

    private val TASK_KINDS = setOf("", "Task", "ClusterTask")

    private class Converter(val file: String) {
        fun src(e: PsiElement?): SourceRef =
            e?.textRange?.let { SourceRef(file, it.startOffset, it.endOffset) } ?: SourceRef.NONE

        fun keySrc(m: YAMLMapping, key: String): SourceRef? = m.getKeyValueByKey(key)?.let { kv -> src(kv.value ?: kv) }

        fun resource(top: YAMLMapping): TektonResource? {
            val api = top.str("apiVersion") ?: return null
            if (!isTektonApiVersion(api)) return null
            val kind = top.str("kind") ?: return null
            val meta = top.map("metadata")
            val name = meta?.str("name") ?: meta?.str("generateName") ?: "(unnamed)"
            val nameSrc = meta?.let { keySrc(it, "name") ?: keySrc(it, "generateName") } ?: src(top)
            val spec = top.map("spec")
            val version = meta?.map("labels")?.str("app.kubernetes.io/version")
            val namespace = (meta?.getKeyValueByKey("namespace")?.value as? YAMLScalar)?.let { Text(it.textValue, "metadata.namespace", src(it)) }
            return when (kind) {
                "Task", "ClusterTask" -> task(api, kind, name, spec, src(top), nameSrc).copy(version = version, namespace = namespace)
                "Pipeline" -> pipeline(api, kind, name, spec, src(top), nameSrc).copy(version = version, annotations = annotations(meta), namespace = namespace)
                "StepAction" -> StepAction(
                    api, kind, name,
                    params = paramSpecs(spec?.seq("params")),
                    results = results(spec?.seq("results")),
                    source = src(top), nameSource = nameSrc, version = version,
                    texts = spec?.let { texts(it, "", emptySet()) } ?: emptyList(),
                    keys = spec?.let { keys(it) } ?: emptyMap(),
                    description = spec?.str("description"),
                )
                "PipelineResource" -> OtherResource(api, kind, name, src(top), nameSrc, pipelineResources = listOf(nameSrc))
                "PipelineRun" -> PipelineRun(
                    api, kind, name,
                    pipelineRef = spec?.map("pipelineRef")?.let { ref(it) },
                    pipelineSpec = spec?.map("pipelineSpec")?.let { pipeline(api, "Pipeline", name, it, src(it), nameSrc) },
                    params = paramValues(spec?.seq("params")),
                    workspaces = workspaceBindings(spec?.seq("workspaces")),
                    source = src(top), nameSource = nameSrc,
                    annotations = annotations(meta),
                    timeouts = spec?.map("timeouts")?.keyValues
                        ?.mapNotNull { kv -> (kv.value as? YAMLScalar)?.let { kv.keyText to Text(it.textValue, "timeouts." + kv.keyText, src(it)) } }
                        ?.toMap() ?: emptyMap(),
                    pipelineResources = listOfNotNull(spec?.getKeyValueByKey("resources")?.let { src(it.key ?: it) }),
                )
                "TaskRun" -> TaskRun(
                    api, kind, name,
                    taskRef = spec?.map("taskRef")?.let { ref(it) },
                    taskSpec = spec?.map("taskSpec")?.let { task(api, "Task", name, it, src(it), nameSrc) },
                    params = paramValues(spec?.seq("params")),
                    workspaces = workspaceBindings(spec?.seq("workspaces")),
                    source = src(top), nameSource = nameSrc,
                )
                "TriggerTemplate" -> triggerTemplate(api, kind, name, spec, src(top), nameSrc)
                "TriggerBinding", "ClusterTriggerBinding" -> TriggerBinding(api, kind, name, paramValues(spec?.seq("params")), src(top), nameSrc)
                "Trigger" -> Trigger(
                    api, kind, name,
                    spec = spec?.let { triggerSpec(it) } ?: TriggerSpec(null, emptyList(), null, emptyList(), src(top)),
                    labels = strings(meta?.map("labels")),
                    source = src(top), nameSource = nameSrc, namespace = namespace?.text,
                )
                "EventListener" -> EventListener(
                    api, kind, name,
                    triggers = spec?.seq("triggers").maps().map { triggerSpec(it) },
                    groups = spec?.seq("triggerGroups").maps().map { g ->
                        TriggerGroup(g.str("name") ?: "", interceptors(g.seq("interceptors")),
                            triggerSelector(g.map("triggerSelector")), src(g))
                    },
                    source = src(top), nameSource = nameSrc,
                    selector = triggerSelector(spec), namespace = namespace?.text,
                )
                else -> OtherResource(api, kind, name, src(top), nameSrc)
            }
        }

        // ---- Triggers ----

        fun triggerTemplate(api: String, kind: String, name: String, spec: YAMLMapping?, source: SourceRef, nameSrc: SourceRef) = TriggerTemplate(
            api, kind, name,
            params = paramSpecs(spec?.seq("params")),
            templates = spec?.seq("resourcetemplates")?.items?.mapNotNull { it.value as? YAMLMapping }?.map { m ->
                ResourceTemplate(m.str("apiVersion"), m.str("kind"), src(m), resource(m))
            } ?: emptyList(),
            source = source, nameSource = nameSrc,
            texts = spec?.let { texts(it, "", emptySet()) } ?: emptyList(),
        )

        fun triggerSpec(m: YAMLMapping): TriggerSpec {
            val tpl = m.map("template")?.let { t ->
                // v1alpha1 wrote `template.name`; v1beta1 `template.ref`.
                val ref = t.str("ref") ?: t.str("name")
                TemplateEntry(
                    ref,
                    t.map("spec")?.let { triggerTemplate(t.str("apiversion") ?: "triggers.tekton.dev/v1beta1", "TriggerTemplate", "(inline)", it, src(it), src(t)) },
                    src(t),
                    keySrc(t, "ref") ?: keySrc(t, "name") ?: src(t),
                )
            }
            return TriggerSpec(
                name = m.str("name"),
                bindings = m.seq("bindings").maps().map { b ->
                    BindingEntry(b.str("ref"), b.str("kind"), b.str("name"), b.str("value"), src(b), canon(b), keySrc(b, "ref") ?: src(b))
                },
                template = tpl,
                interceptors = interceptors(m.seq("interceptors")),
                source = src(m),
                nameSource = keySrc(m, "name") ?: src(m),
                triggerRef = m.str("triggerRef")?.let { Ref.Local(it, "Trigger", keySrc(m, "triggerRef") ?: src(m)) },
                serviceAccountName = m.str("serviceAccountName"),
            )
        }

        fun interceptors(s: YAMLSequence?): List<Interceptor> = s.maps().map { m ->
            val ref = m.map("ref")
            // v1alpha1 also takes `cel:`, `github:`, ... in place of a ref with params (tektoncd-triggers
            // pkg/apis/triggers/v1alpha1/trigger_types.go:104-107).
            val own = (listOf("cel", "github", "gitlab", "bitbucket").takeIf { ref == null } ?: emptyList()).plus("webhook")
                .firstOrNull { m.getKeyValueByKey(it) != null }
            val label = ref?.str("name") ?: own ?: "?"
            @Suppress("UNCHECKED_CAST")
            val params = if (ref != null) m.seq("params").maps().associate { (it.str("name") ?: "") to plain(it.getKeyValueByKey("value")?.value) }
            else own?.let { plain(m.getKeyValueByKey(it)?.value) as? Map<String, Any?> } ?: emptyMap()
            // An empty kind means ClusterInterceptor (v1beta1/trigger_types.go:129-131).
            val kind = ref?.str("kind")
            // The display name does not change what the interceptor does.
            Interceptor(label, m.str("name"), src(m), canon(m, skip = "name"), params, kind.isNullOrEmpty() || kind == "ClusterInterceptor")
        }

        /** [v] as a String, List or Map. */
        fun plain(v: YAMLValue?): Any? = when (v) {
            is YAMLScalar -> v.textValue
            is YAMLSequence -> v.items.map { plain(it.value) }
            is YAMLMapping -> v.keyValues.associate { it.keyText to plain(it.value) }
            else -> null
        }

        /** The `labelSelector` and `namespaceSelector` in [m] (an EventListener spec or a group's `triggerSelector`). */
        fun triggerSelector(m: YAMLMapping?): TriggerSelector {
            fun list(s: YAMLSequence?) = s?.items?.mapNotNull { (it.value as? YAMLScalar)?.textValue } ?: emptyList()
            return TriggerSelector(
                m?.map("labelSelector")?.let { l ->
                    LabelSelector(strings(l.map("matchLabels")), l.seq("matchExpressions").maps().map { e ->
                        LabelExpression(e.str("key") ?: "", e.str("operator") ?: "", list(e.seq("values")))
                    })
                },
                list(m?.map("namespaceSelector")?.seq("matchNames")),
            )
        }

        fun strings(m: YAMLMapping?): Map<String, String> = m?.keyValues
            ?.mapNotNull { kv -> (kv.value as? YAMLScalar)?.let { kv.keyText to it.textValue } }?.toMap() ?: emptyMap()

        /** [v] as text with mapping keys sorted, so equal YAML compares equal whatever the key order. */
        fun canon(v: YAMLValue?, skip: String? = null): String = when (v) {
            null -> ""
            is YAMLScalar -> v.textValue
            is YAMLSequence -> v.items.joinToString(",", "[", "]") { canon(it.value) }
            is YAMLMapping -> v.keyValues.filter { it.keyText != skip }.sortedBy { it.keyText }
                .joinToString(",", "{", "}") { it.keyText + ":" + canon(it.value) }
            else -> v.text
        }

        fun annotations(meta: YAMLMapping?): Map<String, String> = meta?.map("annotations")?.keyValues
            ?.mapNotNull { kv -> (kv.value as? YAMLScalar)?.let { kv.keyText to it.textValue } }?.toMap() ?: emptyMap()

        fun task(api: String, kind: String, name: String, spec: YAMLMapping?, source: SourceRef, nameSrc: SourceRef) = Task(
            api, kind, name,
            params = paramSpecs(spec?.seq("params")),
            results = results(spec?.seq("results")),
            workspaces = workspaceDecls(spec?.seq("workspaces")),
            steps = spec?.seq("steps").maps().map { m ->
                Step(m.str("name"), m.str("image"), m.map("ref")?.let { stepRef(it) }, src(m), paramValues(m.seq("params")), keys(m))
            },
            sidecars = spec?.seq("sidecars").maps().map { m -> Step(m.str("name"), m.str("image"), null, src(m), keys = keys(m)) },
            source = source, nameSource = nameSrc,
            texts = spec?.let { texts(it, "", emptySet()) } ?: emptyList(),
            pipelineResources = listOfNotNull(spec?.getKeyValueByKey("resources")?.let { src(it.key ?: it) }),
            description = spec?.str("description"),
        )

        fun results(s: YAMLSequence?): List<ResultDecl> = s.maps().map { m ->
            ResultDecl(m.str("name") ?: "", paramType(m.str("type")), m.str("description"), src(m),
                keySrc(m, "name") ?: src(m), m.getKeyValueByKey("value") != null)
        }

        /** A mapping's keys, each with the source of its key text. */
        fun keys(m: YAMLMapping): Map<String, SourceRef> = m.keyValues.associate { it.keyText to src(it.key ?: it) }

        /**
         * A step's `ref:`, always to a StepAction: by name, or through a resolver, which is told the
         * kind it fetches (an added `kind: stepaction` param, as the hub resolver spells it).
         */
        fun stepRef(m: YAMLMapping): Ref = when (val r = ref(m)) {
            is Ref.Local -> r.copy(kind = "StepAction")
            is Ref.Resolver -> if (r.params.any { it.name == "kind" }) r
                else r.copy(params = r.params + ParamValue("kind", Value.Str("stepaction", r.source), r.source))
        }

        /**
         * All scalars below [v] with their paths, skipping descriptions, declaration names and the
         * keys in [skip] (relative to [v]).
         */
        fun texts(v: YAMLValue, path: String, skip: Set<String>): List<Text> {
            val out = ArrayList<Text>()
            fun walk(v: YAMLValue?, path: String) {
                when (v) {
                    is YAMLScalar -> out += Text(v.textValue, path, src(v))
                    is YAMLSequence -> v.items.forEachIndexed { i, it -> walk(it.value, "$path.$i") }
                    is YAMLMapping -> v.keyValues.forEach { kv ->
                        val p = if (path.isEmpty()) kv.keyText else "${path}.${kv.keyText}"
                        if (kv.keyText != "description" && p !in skip) walk(kv.value, p)
                    }
                    else -> {}
                }
            }
            walk(v, path)
            return out
        }

        fun pipeline(api: String, kind: String, name: String, spec: YAMLMapping?, source: SourceRef, nameSrc: SourceRef): Pipeline = Pipeline(
            api, kind, name,
            params = paramSpecs(spec?.seq("params")),
            workspaces = workspaceDecls(spec?.seq("workspaces")),
            results = spec?.seq("results").maps().map { m ->
                val v = m.getKeyValueByKey("value")?.value
                PipelineResult(m.str("name") ?: "", value(v) ?: Value.Str("", src(m)), src(m))
            },
            tasks = spec?.seq("tasks").maps().map { pipelineTask(api, it) },
            finally = spec?.seq("finally").maps().map { pipelineTask(api, it) },
            source = source, nameSource = nameSrc,
            pipelineResources = listOfNotNull(spec?.getKeyValueByKey("resources")?.let { src(it.key ?: it) }),
            description = spec?.str("description"),
            displayName = spec?.str("displayName")?.takeIf { it.isNotEmpty() },
        )

        fun pipelineTask(api: String, m: YAMLMapping): PipelineTask {
            val taskRef = m.map("taskRef")
            val pipelineRef = m.map("pipelineRef")
            val target = when {
                taskRef != null -> {
                    val refApi = taskRef.str("apiVersion").orEmpty()
                    val refKind = taskRef.str("kind").orEmpty()
                    // Tekton (PipelineTask.validate): a ref with an apiVersion, or with a kind other
                    // than Task, is a custom task (CustomRun), even `tekton.dev/v1` + `Task`.
                    // ClusterTask is the deprecated v1beta1 kind (TKN-S019).
                    if (refApi.isNotEmpty() || refKind !in TASK_KINDS) {
                        TaskTarget.Custom(refApi, refKind, taskRef.str("name"), src(taskRef))
                    } else {
                        TaskTarget.TaskByRef(ref(taskRef))
                    }
                }
                m.map("taskSpec") != null -> {
                    val ts = m.map("taskSpec")!!
                    val customApi = ts.str("apiVersion").orEmpty()
                    val customKind = ts.str("kind").orEmpty()
                    // With steps it is a Task whatever it says (Tekton rejects the apiVersion/kind then).
                    if ((customApi.isNotEmpty() || customKind !in TASK_KINDS) && ts.getKeyValueByKey("steps") == null)
                        TaskTarget.Custom(customApi, customKind, null, src(ts), inline = true)
                    else TaskTarget.InlineTask(task(api, "Task", m.str("name") ?: "", ts, src(ts), src(ts)))
                }
                pipelineRef != null -> TaskTarget.PipelineByRef(ref(pipelineRef))
                m.map("pipelineSpec") != null -> TaskTarget.InlinePipeline(
                    pipeline(api, "Pipeline", m.str("name") ?: "", m.map("pipelineSpec"), src(m.map("pipelineSpec")), src(m))
                )
                else -> TaskTarget.Missing
            }
            return PipelineTask(
                name = m.str("name") ?: "",
                target = target,
                params = paramValues(m.seq("params")),
                // An omitted `workspace:` means the pipeline workspace of the same name.
                workspaces = workspaceBindings(m.seq("workspaces")).map { if (it.workspace == null) it.copy(workspace = it.name) else it },
                runAfter = m.seq("runAfter")?.items?.mapNotNull { (it.value as? YAMLScalar)?.textValue } ?: emptyList(),
                runAfterSources = m.seq("runAfter")?.items?.mapNotNull { (it.value as? YAMLScalar)?.let { s -> src(s) } } ?: emptyList(),
                texts = texts(m, "", setOf("taskSpec", "pipelineSpec", "name", "runAfter")),
                targetKeys = listOf("taskRef", "taskSpec", "pipelineRef", "pipelineSpec").filter { m.getKeyValueByKey(it) != null },
                pipelineResources = listOfNotNull(m.getKeyValueByKey("resources")?.let { src(it.key ?: it) }),
                whenExprs = m.seq("when").maps().map { w ->
                    WhenExpr(
                        input = w.str("input") ?: "",
                        operator = w.str("operator") ?: "",
                        values = w.seq("values")?.items?.mapNotNull { (it.value as? YAMLScalar)?.textValue } ?: emptyList(),
                        cel = w.str("cel"),
                        source = src(w),
                    )
                },
                matrix = m.map("matrix")?.let { mx ->
                    Matrix(paramValues(mx.seq("params")), src(mx), mx.seq("include").maps().flatMap { paramValues(it.seq("params")) })
                },
                source = src(m),
                nameSource = keySrc(m, "name") ?: src(m),
            )
        }

        fun ref(m: YAMLMapping): Ref {
            val resolver = m.str("resolver")
            if (resolver != null) return Ref.Resolver(resolver, paramValues(m.seq("params")), src(m))
            // v1beta1 bundle refs are normalised to the bundles resolver.
            val bundle = m.str("bundle")
            if (bundle != null) {
                return Ref.Resolver(
                    "bundles",
                    listOf(
                        ParamValue("bundle", Value.Str(bundle, src(m)), src(m)),
                        ParamValue("name", Value.Str(m.str("name") ?: "", src(m)), src(m)),
                    ),
                    src(m),
                )
            }
            return Ref.Local(m.str("name") ?: "", m.str("kind"), keySrc(m, "name") ?: src(m), m.str("version"))
        }

        fun paramSpecs(s: YAMLSequence?): List<ParamSpec> = s.maps().map { m ->
            val default = m.getKeyValueByKey("default")?.value
            ParamSpec(
                name = m.str("name") ?: "",
                type = paramType(m.str("type")) .let { t ->
                    // Tekton's order when `type` is absent: `properties` → object, then the default's shape.
                    if (m.str("type") == null) when {
                        m.getKeyValueByKey("properties") != null -> ParamType.OBJECT
                        default is YAMLSequence -> ParamType.ARRAY
                        default is YAMLMapping -> ParamType.OBJECT
                        else -> t
                    } else t
                },
                default = value(default),
                description = m.str("description"),
                source = src(m),
                nameSource = keySrc(m, "name") ?: src(m),
                properties = m.map("properties")?.keyValues?.map { it.keyText },
                typeText = m.str("type"),
                typeSource = keySrc(m, "type"),
            )
        }

        fun paramValues(s: YAMLSequence?): List<ParamValue> = s.maps().map { m ->
            val v = m.getKeyValueByKey("value")?.value
            ParamValue(m.str("name") ?: "", value(v) ?: Value.Str("", src(m)), src(m), keySrc(m, "name") ?: src(m))
        }

        fun workspaceDecls(s: YAMLSequence?): List<WorkspaceDecl> = s.maps().map { m ->
            WorkspaceDecl(m.str("name") ?: "", m.str("optional") == "true", m.str("readOnly") == "true", src(m), keySrc(m, "name") ?: src(m))
        }

        fun workspaceBindings(s: YAMLSequence?): List<WorkspaceBinding> = s.maps().map { m ->
            WorkspaceBinding(m.str("name") ?: "", m.str("workspace"), m.str("subPath"), src(m), keySrc(m, "name") ?: src(m))
        }

        fun value(v: YAMLValue?): Value? = when (v) {
            null -> null
            is YAMLScalar -> scalar(v)
            is YAMLSequence -> Value.Arr(v.items.mapNotNull { it.value as? YAMLScalar }.map { scalar(it) }, src(v))
            is YAMLMapping -> Value.Obj(
                v.keyValues.mapNotNull { kv -> (kv.value as? YAMLScalar)?.let { kv.keyText to scalar(it) } }.toMap(),
                src(v),
            )
            else -> Value.Str(v.text, src(v))
        }

        fun scalar(s: YAMLScalar) = Value.Str(s.textValue, src(s))
    }
}

internal fun paramType(t: String?): ParamType = when (t) {
    "array" -> ParamType.ARRAY
    "object" -> ParamType.OBJECT
    else -> ParamType.STRING
}

internal fun YAMLMapping.str(key: String): String? = (getKeyValueByKey(key)?.value as? YAMLScalar)?.textValue
internal fun YAMLMapping.map(key: String): YAMLMapping? = getKeyValueByKey(key)?.value as? YAMLMapping
internal fun YAMLMapping.seq(key: String): YAMLSequence? = getKeyValueByKey(key)?.value as? YAMLSequence
internal fun YAMLSequence?.maps(): List<YAMLMapping> = this?.items?.mapNotNull { it.value as? YAMLMapping } ?: emptyList()
