package com.laamella.tekton.ide.graph

import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class GraphTabsTest : BasePlatformTestCase() {
    private fun pipeline(name: String) = """
        apiVersion: tekton.dev/v1
        kind: Pipeline
        metadata:
          name: $name
        spec:
          tasks:
            - name: a
              taskSpec:
                steps:
                  - image: alpine
    """.trimIndent()

    // The light test FileEditorManager opens text editors only, so the editors are created through the registered provider.
    fun testOneEditorPerPipelineNamedAfterIt() {
        val build = myFixture.addFileToProject("build.yaml", pipeline("build")).virtualFile
        val deploy = myFixture.addFileToProject("deploy.yaml", pipeline("deploy")).virtualFile
        val files = listOf(TektonGraphFile(GraphTarget("Pipeline", "build", build.url)), TektonGraphFile(GraphTarget("Pipeline", "deploy", deploy.url)))
        assertEquals(listOf("build", "deploy"), files.map { it.name })

        val provider = FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList.filterIsInstance<TektonGraphEditorProvider>().single()
        assertFalse(provider.accept(project, build))
        val editors = files.map { assertTrue(provider.accept(project, it)); provider.createEditor(project, it) as TektonGraphEditor }
        try {
            assertEquals(listOf("build", "deploy"), editors.map { it.panel.target?.name })
        } finally {
            editors.forEach { Disposer.dispose(it) }
        }

        val tabs = EditorTabTitleProvider.EP_NAME.extensionList.filterIsInstance<TektonGraphTabTitleProvider>().single()
        assertEquals("build", tabs.getEditorTabTitle(project, files[0]))
        assertEquals("Pipeline build in ${build.presentableUrl}", tabs.getEditorTabTooltipText(project, files[0]))
        assertNull(tabs.getEditorTabTitle(project, build))
    }

    /** An editor whose Pipeline is gone says which one is missing, and keeps it as its target. */
    fun testMissingTargetIsNamed() {
        val psi = myFixture.addFileToProject("build.yaml", pipeline("other"))
        val provider = FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList.filterIsInstance<TektonGraphEditorProvider>().single()
        val editor = provider.createEditor(project, TektonGraphFile(GraphTarget("Pipeline", "build", psi.virtualFile.url))) as TektonGraphEditor
        try {
            val c = com.intellij.util.ui.UIUtil.findComponentOfType(editor.panel, GraphComponent::class.java)!!
            repeat(3) {
                com.intellij.openapi.application.impl.NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
                com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            }
            assertEquals("Pipeline build in build.yaml not found.", c.emptyText)
            assertEquals("build", editor.panel.target?.name)
        } finally {
            Disposer.dispose(editor)
        }
    }

    fun testEmbeddedChildPipelineOpensInItsOwnTab() {
        val parent = myFixture.addFileToProject("parent.yaml", """
            apiVersion: tekton.dev/v1
            kind: Pipeline
            metadata:
              name: parent
            spec:
              tasks:
                - name: child
                  pipelineSpec:
                    tasks:
                      - name: inner
                        taskSpec:
                          steps:
                            - image: alpine
        """.trimIndent()).virtualFile
        val provider = FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList.filterIsInstance<TektonGraphEditorProvider>().single()
        val editor = provider.createEditor(project, TektonGraphFile(GraphTarget("Pipeline", "child", parent.url))) as TektonGraphEditor
        try {
            repeat(3) {
                com.intellij.openapi.application.impl.NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
                com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            }
            assertEquals("child", editor.panel.target?.name)
        } finally {
            Disposer.dispose(editor)
        }
    }

    // The IDE reopens last session's tabs by URL (EditorsSplitters.resolveFileOrLogError); a mock:// URL never resolved.
    fun testGraphTabsCanBeFoundAgainByUrl() {
        val yaml = myFixture.addFileToProject("dir/p q.yaml", pipeline("p")).virtualFile
        val target = GraphTarget("Pipeline", "p", yaml.url)
        val file = TektonGraphFileSystem.getInstance().fileFor(target, "p · dir", "My & Pipeline?")
        val vfm = com.intellij.openapi.vfs.VirtualFileManager.getInstance()
        assertTrue(file.url, file.url.startsWith("tekton-graph://"))
        assertSame(file, vfm.findFileByUrl(file.url))
        assertSame(file, TektonGraphFileSystem.getInstance().fileFor(target))

        // After a restart nothing is cached: the URL alone gives the tab back.
        val again = TektonGraphFileSystem().findFileByPath(file.path) as TektonGraphFile
        assertEquals(target, again.target)
        assertEquals("p · dir", again.name)
        assertEquals("My & Pipeline?", again.displayName)

        com.intellij.openapi.application.WriteAction.run<Exception> { yaml.delete(this) }
        assertNull(TektonGraphFileSystem().findFileByPath(file.path))
    }

    fun testSameNamedPipelinesGetTheirVersionInTheTitle() {
        val urls = listOf("0.1", "0.2", "0.3").map { myFixture.addFileToProject("task/check/$it/tests/p.yaml", pipeline("check")).virtualFile.url }
        val other = myFixture.addFileToProject("unique.yaml", pipeline("unique")).virtualFile.url
        val service = TektonGraphService.getInstance(project)
        assertEquals(listOf("check · 0.1", "check · 0.2", "check · 0.3"), urls.map { service.titleOf(GraphTarget("Pipeline", "check", it)) })
        assertEquals("unique", service.titleOf(GraphTarget("Pipeline", "unique", other)))
    }
}
