package com.laamella.tekton.sources

import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals

class DirScannerTest {
    @Test
    fun keysPerDocument() {
        val text = """
            apiVersion: tekton.dev/v1
            kind: Task
            metadata:
              labels:
                name: not-this
              name: build
            ---
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: cm
            ---
            kind: Pipeline
            apiVersion: tekton.dev/v1beta1
            metadata: {name: inline-not-supported}
            ---
            apiVersion: tekton.dev/v1beta1
            kind: StepAction
            metadata:
              name: "step"
        """.trimIndent()
        assertEquals(listOf("Task/build", "StepAction/step"), DirScanner.keys(text))
    }

    @Test
    fun scanSkipsDotDirs() {
        val root = Files.createTempDirectory("scan")
        val t = "apiVersion: tekton.dev/v1\nkind: Task\nmetadata:\n  name: a\n"
        Files.createDirectories(root.resolve("task/a/0.1")).resolve("a.yaml").let { Files.writeString(it, t) }
        Files.createDirectories(root.resolve(".git")).resolve("a.yaml").let { Files.writeString(it, t) }
        Files.writeString(root.resolve("README.md"), t)
        assertEquals(mapOf("Task/a" to listOf(root.resolve("task/a/0.1/a.yaml"))), DirScanner.scan(root))
    }
}
