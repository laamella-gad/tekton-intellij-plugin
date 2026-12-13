package com.laamella.tekton.ide.sources

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.laamella.tekton.model.Ref
import com.laamella.tekton.sources.FetchException
import com.laamella.tekton.sources.Fetcher
import com.laamella.tekton.sources.Remote
import com.laamella.tekton.sources.Remotes
import com.laamella.tekton.sources.Source
import com.laamella.tekton.sources.SourceType
import javax.swing.JButton
import javax.swing.JComponent

/**
 * Edits one task source; with [askScope], also asks whether it is a project or a global source.
 * With [typeLockedBecause] (the dialog was opened for one ref) the type cannot be changed, and the
 * reason is shown under it: only one source type can serve that ref.
 */
class SourceDialog(
    private val project: Project?,
    initial: Source,
    private val askScope: Boolean,
    title: String,
    private val typeLockedBecause: String? = null,
) : DialogWrapper(project) {
    private val type = ComboBox(SourceType.entries.toTypedArray()).apply {
        renderer = textListCellRenderer { it?.label }
        selectedItem = initial.type
        isEnabled = typeLockedBecause == null
    }
    private val location = TextFieldWithBrowseButton().apply {
        text = initial.location
        addActionListener {
            val chooser = FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Directory with Tekton Tasks")
            com.intellij.openapi.fileChooser.FileChooser.chooseFile(chooser, this@SourceDialog.project, null) { text = it.path }
        }
    }
    private val option = JBTextField(initial.option)
    private val projectScope = JBRadioButton("Project (stored in .idea/tekton-viewer.xml, can be shared)", true)
    private val globalScope = JBRadioButton("Global (all projects)")
    private val testResult = JBLabel(" ").apply { setCopyable(true) }
    private val test = JButton("Test").apply { addActionListener { runTest() } }

    init {
        this.title = title
        type.addActionListener { updateHints() }
        updateHints()
        init()
    }

    private fun updateHints() {
        val t = type.item
        location.setButtonEnabled(t == SourceType.DIR)
        location.textField.toolTipText = "e.g. ${t.locationHint}"
        option.isEnabled = t.option != null
        option.toolTipText = t.option
        option.emptyText.text = t.option ?: ""
        testResult.text = " "
    }

    /** Checks the source can be reached (design §9). Contacts only the location typed here. */
    private fun runTest() {
        val s = source
        if (s.location.isEmpty()) return
        val result = ProgressManager.getInstance().runProcessWithProgressSynchronously<Pair<Boolean, String>, Exception>({
            try {
                true to Fetcher().probe(s)
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: FetchException) {
                false to (e.message ?: "failed")
            } catch (e: Exception) {
                false to (e.message?.let { "${e.javaClass.simpleName}: $it" } ?: e.javaClass.simpleName)
            }
        }, "Testing Task Source", true, project)
        testResult.icon = if (result.first) AllIcons.General.InspectionsOK else AllIcons.General.Error
        testResult.text = result.second
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Type:") { cell(type).apply { typeLockedBecause?.let { comment(it) } } }
        row("Location:") { cell(location).align(AlignX.FILL).comment("Directory, repository URL (or prefix), hub endpoint, registry with optional repository prefix, or URL prefix for http refs") }
        row("Option:") { cell(option).align(AlignX.FILL).comment("Git: default revision (main). Hub: artifact (default) or tekton") }
        row("") { cell(test); cell(testResult).align(AlignX.FILL) }
        if (askScope) buttonsGroup {
            row("Scope:") { cell(projectScope) }
            row("") { cell(globalScope) }
        }
    }

    override fun doValidate() =
        if (location.text.isBlank()) com.intellij.openapi.ui.ValidationInfo("Location is required", location) else null

    val source: Source get() = Source(type.item, location.text.trim(), option.text.trim())
    val global: Boolean get() = globalScope.isSelected

    companion object {
        /** Opens the dialog for [ref]: prefilled, with the type locked to the one that can serve it. */
        fun forRef(project: Project, ref: Ref, wantPipeline: Boolean): SourceDialog {
            val initial = prefill(ref, wantPipeline)
            return SourceDialog(project, initial, askScope = true, title = "Add Tekton Task Source", typeLockedBecause = whyOnly(ref, wantPipeline, initial.type))
        }

        /**
         * Why only [type] can serve [ref]. A ref without `resolver:` is looked up by name in the
         * cluster (tektoncd-pipeline `pkg/reconciler/taskrun/resources/taskref.go:126-133`, the
         * `default:` case; only `Resolver != ""` goes to a remote resolver, line 91), so of the
         * plugin's source types only a directory of Tasks can stand in for it.
         */
        private fun whyOnly(ref: Ref, wantPipeline: Boolean, type: SourceType): String = when (ref) {
            is Ref.Local -> "Refs without resolver: are looked up by name in the cluster, so only a directory of Tasks can serve this ref. Git, hub, bundle and URL sources serve resolver: refs only."
            is Ref.Resolver -> when (val r = Remotes.parse(ref, wantPipeline)) {
                is Remote.Other -> "No source type fetches resolver: ${r.resolver} refs; a directory with a Task of the same name can stand in."
                else -> "Only a ${type.label} source can serve a resolver: ${ref.resolver} ref."
            }
        }

        /** A source that would serve [ref], as a starting point for the dialog. */
        fun prefill(ref: Ref, wantPipeline: Boolean): Source = when (ref) {
            is Ref.Local -> Source(SourceType.DIR, "")
            is Ref.Resolver -> when (val r = Remotes.parse(ref, wantPipeline)) {
                is Remote.Git -> Source(SourceType.GIT, r.url)
                is Remote.Hub -> if (r.type == "tekton") Source(SourceType.HUB, "", "tekton") else Source(SourceType.HUB, "https://artifacthub.io")
                is Remote.Bundle -> Fetcher.Image.parse(r.image).let { i ->
                    val host = if (i.registry == "registry-1.docker.io") "docker.io" else i.registry
                    Source(SourceType.OCI, "$host/${i.repository.substringBeforeLast('/')}")
                }
                is Remote.Http -> Source(SourceType.URL, r.url.substringBeforeLast('/', "") + "/")
                is Remote.Other -> Source(SourceType.DIR, "")
            }
        }
    }
}

/** Picks an ignore pattern for an unresolved ref, and its scope. */
class IgnoreDialog(project: Project, patterns: List<String>) : DialogWrapper(project) {
    private val pattern = ComboBox(patterns.toTypedArray()).apply { isEditable = true }
    private val projectScope = JBRadioButton("Project", true)
    private val globalScope = JBRadioButton("Global (all projects)")

    init {
        title = "Ignore Unresolved Tekton Ref"
        init()
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Pattern:") { cell(pattern).align(AlignX.FILL).comment("Matched against kind/name or resolver/name; * matches anything") }
        buttonsGroup {
            row("Scope:") { cell(projectScope) }
            row("") { cell(globalScope) }
        }
    }

    val value: String get() = (pattern.editor.item as? String ?: pattern.item ?: "").trim()
    val global: Boolean get() = globalScope.isSelected

    companion object {
        fun patterns(ref: Ref, wantPipeline: Boolean): List<String> {
            val key = Remotes.ignoreKey(ref, wantPipeline)
            val all = key.substringBefore('/') + "/*"
            return listOf(key, all).distinct()
        }
    }
}
