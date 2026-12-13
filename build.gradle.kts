import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

group = "com.laamella.tekton"
version = "0.1.1"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // The IDE supplies the Kotlin stdlib; 2025.1 bundles Kotlin 2.1.
        apiVersion.set(KotlinVersion.KOTLIN_2_1)
        languageVersion.set(KotlinVersion.KOTLIN_2_1)
    }
}

dependencies {
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        intellijIdeaCommunity("2025.1")
        bundledPlugin("org.jetbrains.plugins.yaml")
        // YAML depends on the JSON plugin since 2024.3; without it YAML is disabled in tests.
        bundledPlugin("com.intellij.modules.json")
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "com.laamella.tekton"
        name = "Tekton Pipelines: Viewer & Lint"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "251"
            untilBuild = provider { null }
        }
        changeNotes = """
            <p>0.1.1</p>
            <ul>
                <li>Fixed an error in IntelliJ IDEA 2026.3 while a graph is loading.</li>
                <li>The icon that opens the graph is now an eye.</li>
            </ul>
            <p>0.1.0: first release</p>
            <ul>
                <li>Pipeline graph in a split editor or its own tab: tasks, run order, param and result flow, when-guards, workspaces.</li>
                <li>EventListener view: what each event starts, from interceptors and bindings to the runs and their pipelines.</li>
                <li>"Used by" gutter icon on Tasks, ClusterTasks and StepActions.</li>
                <li>Inspections for references, params and workspaces, pipeline structure, deprecated API, variable syntax and best practices.</li>
                <li>Task sources: local directories, git, Artifact Hub, OCI bundles and URL prefixes, with a cache and an offline mode.</li>
            </ul>
        """.trimIndent()
    }
    buildSearchableOptions = false
}
