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

    @Test
    fun nestedAndUnclosed() {
        val refs = VarRefs.find("x=$(cat $(workspaces.src.path)/f) $(echo $(params.a)) $(oops $(params.b)")
        assertEquals("src", assertIs<VarRef.Workspace>(refs[0]).name)
        assertEquals(listOf("a", "b"), refs.filterIsInstance<VarRef.Param>().map { it.name })
    }

    @Test
    fun indexingLegacyFinallyAndReason() {
        val refs = VarRefs.find("$(params.arr[0]) $(params['arr'][1]) $(inputs.params.old) $(finally.f.results.r) $(tasks.t.reason)")
        assertEquals(listOf("arr", "arr", "old"), refs.filterIsInstance<VarRef.Param>().map { it.name })
        assertTrue(refs.filterIsInstance<VarRef.Param>().none { it.star })
        assertEquals("f", assertIs<VarRef.TaskResult>(refs[3]).task)
        assertEquals("t", assertIs<VarRef.TaskStatus>(refs[4]).task)
    }
}
