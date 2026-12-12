package com.laamella.tekton.ide.graph

import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.laamella.tekton.analysis.PortState
import com.laamella.tekton.analysis.ViewOptions
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.ide.lint.TektonLint
import com.laamella.tekton.ide.structure.TektonStructureViewProvider
import com.laamella.tekton.loader.PsiLoader
import com.laamella.tekton.model.Pipeline
import com.laamella.tekton.model.PipelineRun
import org.jetbrains.yaml.psi.YAMLFile
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Loads every YAML file under $TEKTON_STRESS_DIR, then builds, lays out and paints every graph and
 * structure view. Skipped when the variable is not set. Report: build/stress/report.txt.
 */
class StressTest : BasePlatformTestCase() {
    fun testStress() {
        val dir = System.getenv("TEKTON_STRESS_DIR")?.let(::File) ?: return
        val out = File("build/stress").apply { deleteRecursively(); mkdirs() }
        val files = dir.walkTopDown().onEnter { it.name != ".git" }
            .filter { it.isFile && (it.extension == "yaml" || it.extension == "yml") }.toList()
        val psi = files.map { f -> myFixture.addFileToProject(f.relativeTo(dir).path, f.readText()) as? YAMLFile }
        val report = StringBuilder()
        val failures = ArrayList<String>()
        var graphs = 0
        val lint = StringBuilder()
        val ruleCounts = java.util.TreeMap<String, Int>()
        for ((i, f) in psi.withIndex()) {
            f ?: continue
            val rel = files[i].relativeTo(dir).path
            try {
                val sv = TektonStructureViewProvider().getStructureViewBuilder(f.fileType, f.virtualFile, project) as? TreeBasedStructureViewBuilder
                sv?.createStructureViewModel(null)?.let { m ->
                    fun walk(e: TreeElement) { e.presentation.presentableText; e.children.forEach(::walk) }
                    walk(m.root); m.dispose()
                }
            } catch (t: Throwable) { failures += "$rel structure: $t" }
            try {
                val text = f.text
                for (fd in TektonLint.findings(f)) {
                    ruleCounts.merge("${fd.ruleId} ${fd.severity}", 1, Int::plus)
                    val line = text.substring(0, fd.source.startOffset.coerceAtMost(text.length)).count { it == '\n' } + 1
                    lint.append("$rel:$line ${fd.ruleId} ${fd.severity} ${fd.message}${fd.refText?.let { " [$it]" } ?: ""}\n")
                }
            } catch (t: Throwable) { failures += "$rel lint: $t\n    " + t.stackTrace.filter { "laamella" in it.className }.take(4).joinToString("\n    ") }
            val resources = try { PsiLoader.load(f).map { it.resource } } catch (t: Throwable) { failures += "$rel load: $t"; continue }
            for (r in resources) {
                if (r is com.laamella.tekton.model.EventListener) {
                    try {
                        val g = TektonModel.triggerGraph(project, r, f)
                        graphs++
                        val c = GraphComponent(project)
                        c.setGraph(g, false)
                        for (o in listOf(ViewOptions(), ViewOptions(collapse = true))) {
                            c.setOptions(o)
                            val d = c.preferredSize
                            c.setSize(d)
                            val img = BufferedImage(d.width, d.height, BufferedImage.TYPE_INT_ARGB)
                            img.createGraphics().also { c.paint(it); it.dispose() }
                            if (o == ViewOptions()) ImageIO.write(img, "png", File(out, "${rel.replace('/', '_')}-${r.name}.png"))
                        }
                        val ns = g.nodes.filterIsInstance<com.laamella.tekton.analysis.ElementNode>()
                        report.append("$rel EventListener/${r.name}: nodes=${ns.size} edges=${g.edges.size} " +
                            "unresolved=${ns.count { it.unresolved }} issues=${ns.sumOf { it.issues.size }}\n")
                    } catch (t: Throwable) { failures += "$rel ${r.kind}/${r.name}: $t\n    " + t.stackTrace.filter { "laamella" in it.className }.take(4).joinToString("\n    ") }
                    continue
                }
                if (r !is Pipeline && r !is PipelineRun) continue
                try {
                    val p = TektonModel.pipelineOf(project, r, f) ?: run { report.append("$rel ${r.kind}/${r.name}: no pipeline (ref not found)\n"); null } ?: continue
                    val g = TektonModel.graph(project, p, f)
                    graphs++
                    val c = GraphComponent(project)
                    c.setGraph(g, false)
                    var img: BufferedImage? = null
                    val t0 = System.nanoTime()
                    for (o in listOf(ViewOptions(), ViewOptions(true, true, true, true, false), ViewOptions(collapse = true))) {
                        c.setOptions(o)
                        val d = c.preferredSize
                        c.setSize(d)
                        img = BufferedImage(d.width, d.height, BufferedImage.TYPE_INT_ARGB)
                        img.createGraphics().also { c.paint(it); it.dispose() }
                        if (o == ViewOptions()) ImageIO.write(img, "png", File(out, "${rel.replace('/', '_')}-${r.name}.png"))
                        if (o.workspaces) ImageIO.write(img, "png", File(out, "${rel.replace('/', '_')}-${r.name}-all.png"))
                    }
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    val tasks = g.taskNodes
                    val ports = tasks.flatMap { it.inputs + it.workspaces }
                    report.append("$rel ${r.kind}/${r.name}: tasks=${tasks.size} edges=${g.edges.size} " +
                        "unresolved=${tasks.count { it.isUnresolved }} custom=${tasks.count { it.isCustom }} " +
                        "missing=${ports.count { it.state == PortState.MISSING_REQUIRED }} unknown=${ports.count { it.state == PortState.UNKNOWN }} " +
                        "size=${c.preferredSize.width}x${c.preferredSize.height} paint3=${ms}ms\n")
                    for (t in tasks) for (pt in t.inputs + t.workspaces)
                        if (pt.state == PortState.MISSING_REQUIRED || pt.state == PortState.UNKNOWN)
                            report.append("    ${pt.state} ${t.id}.${pt.name}${if (pt in t.workspaces) " (workspace)" else ""}\n")
                } catch (t: Throwable) {
                    failures += "$rel ${r.kind}/${r.name}: $t\n    " + t.stackTrace.filter { "laamella" in it.className }.take(4).joinToString("\n    ")
                }
            }
        }
        report.append("\nfiles=${files.size} graphs=$graphs failures=${failures.size}\n").append(failures.joinToString("\n"))
        File(out, "report.txt").writeText(report.toString())
        File(out, "lint.txt").writeText(ruleCounts.entries.joinToString("\n", postfix = "\n\n") { "${it.key}: ${it.value}" } + lint)
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
