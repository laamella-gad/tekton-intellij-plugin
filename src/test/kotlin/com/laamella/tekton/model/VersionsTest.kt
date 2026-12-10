package com.laamella.tekton.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VersionsTest {
    private fun task(version: String?, file: String = "file:///x.yaml") =
        Task("tekton.dev/v1", "Task", "t", emptyList(), emptyList(), emptyList(), emptyList(), SourceRef(file, 0, 0), version = version)

    private val v01 = task("0.1")
    private val v03 = task("0.3")
    private val v010 = task("0.10")
    private val all = listOf(v01, v010, v03)

    @Test
    fun exactVersion() {
        assertEquals(v03, Versions.pick(all, "0.3"))
        assertNull(Versions.pick(all, "0.4"))
    }

    @Test
    fun minorVersionMatchesFolderOrLabelPrefix() {
        val ko = task("0.1.2", "file:///r/task/ko-oci-ta/0.1/ko-oci-ta.yaml")
        assertEquals(ko, Versions.pick(listOf(ko), "0.1"))
        val p1 = task("0.2.1")
        val p3 = task("0.2.3")
        assertEquals(p3, Versions.pick(listOf(p1, p3), "0.2"))
        assertEquals(p1, Versions.pick(listOf(p1, p3), "0.2.1"))
        assertNull(Versions.pick(listOf(p1, p3), "0.20"))
    }

    @Test
    fun currentLatestAndMissingPickHighest() {
        assertEquals(v010, Versions.pick(all, null))
        assertEquals(v010, Versions.pick(all, "current"))
        assertEquals(v010, Versions.pick(all, "latest"))
    }

    @Test
    fun folderNameIsAVersion() {
        val a = task(null, "file:///repo/task/t/0.2/t.yaml")
        val b = task(null, "file:///repo/task/t/0.4/t.yaml")
        assertEquals(b, Versions.pick(listOf(a, b), "0.4"))
        assertEquals(b, Versions.pick(listOf(a, b), null))
    }

    @Test
    fun sameFolderTreeWinsWithoutVersion() {
        val a = task("0.2", "file:///r/archived/t/0.2/t.yaml")
        val b = task("0.3", "file:///r/archived/t/0.3/t.yaml")
        assertEquals(a, Versions.pick(listOf(a, b), null, "file:///r/archived/t/0.2/tests/p.yaml"))
        assertEquals(b, Versions.pick(listOf(a, b), null, "file:///r/pipelines/p.yaml"))
        assertEquals(b, Versions.pick(listOf(a, b), "current", "file:///r/archived/t/0.2/tests/p.yaml"))
    }

    @Test
    fun fixturesOnlyMatchFromInside() {
        val g = task("0.1", "file:///r/gen/golden/t/base.yaml")
        assertNull(Versions.pick(listOf(g), "current", "file:///r/pipelines/p.yaml"))
        assertEquals(g, Versions.pick(listOf(g), null, "file:///r/gen/golden/t/ta.yaml"))
        assertEquals(g, Versions.pick(listOf(g), null))
    }

    @Test
    fun unversionedCandidatesKeepFirst() {
        val a = task(null)
        val b = task(null)
        assertEquals(0, Versions.compare(null, null))
        assertEquals(a, Versions.pick(listOf(a, b), null))
    }
}
