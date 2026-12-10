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
            return when (kind) {
                "Task", "ClusterTask" -> task(api, kind, name, spec, src(top), nameSrc).copy(version = version)
                "Pipeline" -> pipeline(api, kind, name, spec, src(top), nameSrc).copy(version = version)
                "PipelineRun" -> PipelineRun(
                    api, kind, name,
                    pipelineRef = spec?.map("pipelineRef")?.let { ref(it) },
                    pipelineSpec = spec?.map("pipelineSpec")?.let { pipeline(api, "Pipeline", name, it, src(it), nameSrc) },
                    params = paramValues(spec?.seq("params")),
                    workspaces = workspaceBindings(spec?.seq("workspaces")),
                    source = src(top), nameSource = nameSrc,
                    annotations = meta?.map("annotations")?.keyValues
                        ?.mapNotNull { kv -> (kv.value as? YAMLScalar)?.let { kv.keyText to it.textValue } }?.toMap() ?: emptyMap(),
                )
                else -> OtherResource(api, kind, name, src(top), nameSrc)
            }
        }

        fun task(api: String, kind: String, name: String, spec: YAMLMapping?, source: SourceRef, nameSrc: SourceRef) = Task(
            api, kind, name,
            params = paramSpecs(spec?.seq("params")),
            results = spec?.seq("results").maps().map { m ->
                ResultDecl(m.str("name") ?: "", paramType(m.str("type")), m.str("description"), src(m))
            },
            workspaces = workspaceDecls(spec?.seq("workspaces")),
            steps = spec?.seq("steps").maps().map { m ->
                Step(m.str("name"), m.str("image"), m.map("ref")?.str("name"), src(m))
            },
            source = source, nameSource = nameSrc,
        )

        fun pipeline(api: String, kind: String, name: String, spec: YAMLMapping?, source: SourceRef, nameSrc: SourceRef) = Pipeline(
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
        )

        fun pipelineTask(api: String, m: YAMLMapping): PipelineTask {
            val taskRef = m.map("taskRef")
            val pipelineRef = m.map("pipelineRef")
            val target = when {
                taskRef != null -> {
                    val refApi = taskRef.str("apiVersion")
                    val refKind = taskRef.str("kind")
                    if (refApi != null && !isTektonApiVersion(refApi)) {
                        TaskTarget.Custom(refApi, refKind ?: "?", taskRef.str("name"))
                    } else {
                        TaskTarget.TaskByRef(ref(taskRef))
                    }
                }
                m.map("taskSpec") != null -> {
                    val ts = m.map("taskSpec")!!
                    val customApi = ts.str("apiVersion")
                    if (customApi != null && !isTektonApiVersion(customApi)) TaskTarget.Custom(customApi, ts.str("kind") ?: "?", null)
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
                workspaces = workspaceBindings(m.seq("workspaces")),
                runAfter = m.seq("runAfter")?.items?.mapNotNull { (it.value as? YAMLScalar)?.textValue } ?: emptyList(),
                whenExprs = m.seq("when").maps().map { w ->
                    WhenExpr(
                        input = w.str("input") ?: "",
                        operator = w.str("operator") ?: "",
                        values = w.seq("values")?.items?.mapNotNull { (it.value as? YAMLScalar)?.textValue } ?: emptyList(),
                        cel = w.str("cel"),
                        source = src(w),
                    )
                },
                matrix = m.map("matrix")?.let { mx -> Matrix(paramValues(mx.seq("params")), src(mx)) },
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
                    // Untyped params with a list/map default are arrays/objects.
                    if (m.str("type") == null) when (default) {
                        is YAMLSequence -> ParamType.ARRAY
                        is YAMLMapping -> ParamType.OBJECT
                        else -> t
                    } else t
                },
                default = value(default),
                description = m.str("description"),
                source = src(m),
            )
        }

        fun paramValues(s: YAMLSequence?): List<ParamValue> = s.maps().map { m ->
            val v = m.getKeyValueByKey("value")?.value
            ParamValue(m.str("name") ?: "", value(v) ?: Value.Str("", src(m)), src(m))
        }

        fun workspaceDecls(s: YAMLSequence?): List<WorkspaceDecl> = s.maps().map { m ->
            WorkspaceDecl(m.str("name") ?: "", m.str("optional") == "true", m.str("readOnly") == "true", src(m))
        }

        fun workspaceBindings(s: YAMLSequence?): List<WorkspaceBinding> = s.maps().map { m ->
            WorkspaceBinding(m.str("name") ?: "", m.str("workspace"), m.str("subPath"), src(m))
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
