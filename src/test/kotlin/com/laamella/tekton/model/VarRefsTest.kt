package com.laamella.tekton.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VarRefsTest {
    @Test
    fun paramForms() {
        val refs = VarRefs.find("a $(params.x) b $(params['y']) c $(params[\"z\"]) d $(params.obj.key) e $(params.arr[*])")
        val params = refs.filterIsInstance<VarRef.Param>()
        assertEquals(listOf("x", "y", "z", "obj", "arr"), params.map { it.name })
        assertEquals("key", params[3].key)
        assertTrue(params[4].star)
    }

    @Test
    fun taskResultsStatusWorkspacesContext() {
        val refs = VarRefs.find("$(tasks.build.results.digest) $(tasks.build.status) $(tasks.status) $(workspaces.src.path) $(context.pipelineRun.name)")
        val r = assertIs<VarRef.TaskResult>(refs[0])
        assertEquals("build" to "digest", r.task to r.result)
        assertEquals("build", assertIs<VarRef.TaskStatus>(refs[1]).task)
        assertEquals(null, assertIs<VarRef.TaskStatus>(refs[2]).task)
        assertEquals("src", assertIs<VarRef.Workspace>(refs[3]).name)
        assertIs<VarRef.Context>(refs[4])
    }

    @Test
    fun offsetsAndShellArithmetic() {
        val s = "echo $((1+2)) $(params.x)"
        val refs = VarRefs.find(s)
        assertEquals(1, refs.size)
        assertEquals("$(params.x)", s.substring(refs[0].start, refs[0].end))
    }

    @Test
    fun otherReferences() {
        assertIs<VarRef.Other>(VarRefs.find("$(results.out.path)").single())
    }
}
