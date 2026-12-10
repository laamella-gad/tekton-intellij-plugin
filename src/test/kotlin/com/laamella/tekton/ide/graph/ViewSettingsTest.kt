package com.laamella.tekton.ide.graph

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.Point

class ViewSettingsTest : BasePlatformTestCase() {
    fun testOffsetsRoundTripPerGraph() {
        val s = TektonViewSettings.getInstance(project)
        s.setOffsets("file:///a.yaml#Pipeline/p", mapOf("build" to Point(10, -4), "noop" to Point(0, 0)))
        s.setOffsets("file:///a.yaml#Pipeline/p>sub", mapOf("x" to Point(1, 2)))
        assertEquals(mapOf("build" to Point(10, -4)), s.offsets("file:///a.yaml#Pipeline/p"))
        assertEquals(mapOf("x" to Point(1, 2)), s.offsets("file:///a.yaml#Pipeline/p>sub"))
        s.setOffsets("file:///a.yaml#Pipeline/p", emptyMap())
        assertEquals(emptyMap<String, Point>(), s.offsets("file:///a.yaml#Pipeline/p"))
        assertFalse("file:///a.yaml#Pipeline/p" in s.state.positions)
    }
}
