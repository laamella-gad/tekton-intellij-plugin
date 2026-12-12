package com.laamella.tekton.ide.graph

import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.openapi.application.impl.NonBlockingReadActionImpl

class SplitEditorTest : BasePlatformTestCase() {
    private val twoPipelines = """
        apiVersion: tekton.dev/v1
        kind: Pipeline
        metadata:
          name: first
        spec:
          tasks:
            - name: a
              taskSpec:
                steps:
                  - image: alpine
        ---
        apiVersion: tekton.dev/v1
        kind: PipelineRun
        metadata:
          name: second
        spec:
          pipelineSpec:
            tasks:
              - name: b
                taskSpec:
                  steps:
                    - image: alpine
    """.trimIndent()

    private val task = """
        apiVersion: tekton.dev/v1
        kind: Task
        metadata:
          name: t
        spec:
          steps:
            - image: alpine
    """.trimIndent()

    private fun provider() = FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList.filterIsInstance<TektonSplitEditorProvider>().single()

    private fun settle() {
        repeat(3) {
            NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        }
    }

    fun testOnlyPipelineFilesGetTheSplitEditor() {
        assertTrue(provider().accept(project, myFixture.addFileToProject("p.yaml", twoPipelines).virtualFile))
        assertFalse(provider().accept(project, myFixture.addFileToProject("t.yaml", task).virtualFile))
        assertFalse(provider().accept(project, myFixture.addFileToProject("notes.txt", twoPipelines).virtualFile))
        assertFalse(provider().accept(project, TektonGraphFile(GraphTarget("Pipeline", "first", "temp:///p.yaml"))))
    }

    // Reported: double-click in graph-only layout navigated in the hidden text editor.
    fun testNavigatingFromGraphOnlyLayoutShowsTheText() {
        val file = myFixture.addFileToProject("p.yaml", twoPipelines).virtualFile
        val split = provider().createEditor(project, file) as TextEditorWithPreview
        try {
            split.component
            split.setLayout(TextEditorWithPreview.Layout.SHOW_PREVIEW)
            val offset = twoPipelines.indexOf("name: second")
            split.navigateTo(com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, offset))
            assertEquals(TextEditorWithPreview.Layout.SHOW_EDITOR, split.getLayout())
            assertEquals(offset, split.editor.caretModel.offset)

            // A layout that shows the text is left alone.
            split.setLayout(TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW)
            split.navigateTo(com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, 0))
            assertEquals(TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW, split.getLayout())
        } finally {
            split.setLayout(TextEditorWithPreview.Layout.SHOW_EDITOR) // the layout is stored per file name
            Disposer.dispose(split)
        }
    }

    fun testPreviewShowsThePipelineUnderTheCaret() {
        val file = myFixture.addFileToProject("p.yaml", twoPipelines).virtualFile
        val split = provider().createEditor(project, file) as TextEditorWithPreview
        try {
            split.component // the layout is applied when the component is built
            assertEquals(TextEditorWithPreview.Layout.SHOW_EDITOR, split.getLayout())
            val panel = (split.previewEditor as TektonGraphPreview).panel
            settle()
            assertEquals("first", panel.target?.name) // no caret yet: the file's first pipeline

            split.editor.caretModel.moveToOffset(twoPipelines.indexOf("name: second"))
            settle()
            assertEquals(GraphTarget("PipelineRun", "second", file.url), panel.target)
        } finally {
            Disposer.dispose(split)
        }
    }
}
