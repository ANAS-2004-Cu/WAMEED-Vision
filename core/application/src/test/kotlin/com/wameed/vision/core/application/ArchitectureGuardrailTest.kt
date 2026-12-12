package com.wameed.vision.core.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Automated architecture, manifest, boundary leakage, and module documentation guardrail tests.
 */
class ArchitectureGuardrailTest {

    private val repoRoot: File by lazy { locateRepoRoot() }

    @Test
    fun `core modules have zero forbidden imports and zero forbidden dependencies`() {
        val pureCoreModules = listOf(
            ":core:common",
            ":core:contracts",
            ":core:domain",
            ":core:coordination",
            ":core:application",
        )

        val forbiddenImportPrefixes = listOf(
            "android.",
            "androidx.",
            "org.onnxruntime.",
            "com.google.ai.edge.litert.",
            "androidx.room.",
            "com.wameed.vision.adapters.",
        )

        val forbiddenBuildTokens = listOf(
            "android.",
            "androidx.",
            "com.android",
            "onnxruntime",
            "litert",
            "sherpa-onnx",
            "sqlcipher",
            "camerax",
            "mediapipe",
            "androidx.room",
            ":adapters:",
        )

        for (module in pureCoreModules) {
            val moduleDir = moduleDir(module)
            assertNoForbiddenImports(module, moduleDir, forbiddenImportPrefixes)
            assertNoForbiddenBuildTokens(module, File(moduleDir, "build.gradle.kts"), forbiddenBuildTokens)
        }
    }

    @Test
    fun `adapters android ai-runtime and persistence keep isolation boundaries and leak no native types`() {
        val androidAdapterDir = moduleDir(":adapters:android")
        val forbiddenAndroidTokens = listOf(
            "onnxruntime", "litert", "sherpa-onnx", "sqlcipher", "androidx.room", ":features:", ":adapters:persistence",
        )
        assertNoForbiddenBuildTokens(
            ":adapters:android",
            File(androidAdapterDir, "build.gradle.kts"),
            forbiddenAndroidTokens,
        )

        val aiRuntimeDir = moduleDir(":adapters:ai-runtime")
        val forbiddenAiTokens = listOf(
            "onnxruntime",
            "sherpa-onnx",
            "sqlcipher",
            "androidx.room",
            ":features:",
            ":adapters:android",
            ":adapters:persistence",
        )
        assertNoForbiddenBuildTokens(":adapters:ai-runtime", File(aiRuntimeDir, "build.gradle.kts"), forbiddenAiTokens)

        val persistenceDir = moduleDir(":adapters:persistence")
        val forbiddenPersistenceTokens = listOf(
            "androidx.security:security-crypto",
            "security-crypto",
            ":features:",
            ":adapters:android",
            ":adapters:ai-runtime",
        )
        assertNoForbiddenBuildTokens(
            ":adapters:persistence",
            File(persistenceDir, "build.gradle.kts"),
            forbiddenPersistenceTokens,
        )

        val adapterDirs = listOf(androidAdapterDir, aiRuntimeDir, persistenceDir)
        for (dir in adapterDirs) {
            val mainKtDir = File(dir, "src/main/kotlin")
            val ktFiles = mainKtDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            assertTrue(ktFiles.isNotEmpty(), "${dir.name} must contain Kotlin source files")
            ktFiles.forEach(::assertNoPublicPlatformTypeLeaks)
        }
    }

    private fun assertNoPublicPlatformTypeLeaks(ktFile: File) {
        val leakedTokens = listOf(
            "ImageProxy",
            "HardwareBuffer",
            "AudioRecord",
            "Context",
            "OrtSession",
            "CompiledModel",
            "SQLiteDatabase",
            "RoomEntity",
            "File",
        )
        var inPublicTopLevelType = true
        for ((lineIdx, rawLine) in ktFile.readLines().withIndex()) {
            val trimmed = rawLine.trim()
            if (isTopLevelTypeHeader(rawLine)) {
                inPublicTopLevelType = !trimmed.startsWith("internal ") && !trimmed.startsWith("private ")
            } else if (inPublicTopLevelType && isPublicMemberSignature(rawLine)) {
                for (token in leakedTokens) {
                    assertFalse(
                        Regex("""\b$token\b""").containsMatchIn(trimmed),
                        "Public API leak '$token' in ${ktFile.relativeTo(repoRoot)}:${lineIdx + 1}",
                    )
                }
            }
        }
    }

    private fun isTopLevelTypeHeader(rawLine: String): Boolean {
        val trimmed = rawLine.trim()
        val unindented = rawLine.isNotEmpty() && !rawLine[0].isWhitespace()
        return unindented && Regex("""\b(class|interface|object|enum)\b""").containsMatchIn(trimmed)
    }

    private fun isPublicMemberSignature(rawLine: String): Boolean {
        val indent = rawLine.indexOfFirst { !it.isWhitespace() }
        if (indent != 0 && indent != FOUR_SPACES) return false
        val trimmed = rawLine.trim()
        val isMember = trimmed.startsWith("fun ") ||
            trimmed.startsWith("override fun ") ||
            trimmed.startsWith("val ") ||
            trimmed.startsWith("override val ") ||
            trimmed.startsWith("var ")
        return isMember && !trimmed.startsWith("private ") && !trimmed.startsWith("internal ")
    }

    @Test
    fun `features keep strict isolation and zero isSafe booleans`() {
        val featureModules = listOf(
            ":features:perception" to "com.wameed.vision.features.perception.",
            ":features:spatial-safety" to "com.wameed.vision.features.spatialsafety.",
            ":features:voice" to "com.wameed.vision.features.voice.",
            ":features:memory" to "com.wameed.vision.features.memory.",
            ":features:navigation" to "com.wameed.vision.features.navigation.",
            ":features:agent" to "com.wameed.vision.features.agent.",
        )
        val allForbiddenFeatureImports = listOf(
            "android.",
            "androidx.",
            "org.onnxruntime.",
            "com.google.ai.edge.litert.",
            "androidx.room.",
            "com.wameed.vision.adapters.",
            "com.wameed.vision.features.spatialsafety.",
            "com.wameed.vision.features.perception.",
            "com.wameed.vision.features.voice.",
            "com.wameed.vision.features.memory.",
            "com.wameed.vision.features.navigation.",
            "com.wameed.vision.features.agent.",
        )
        val forbiddenTokens = listOf(
            "android.", "androidx.", "onnxruntime", "litert", "sherpa-onnx",
            "sqlcipher", "camerax", "androidx.room", ":adapters:",
        )
        for ((name, ownPackagePrefix) in featureModules) {
            val dir = moduleDir(name)
            assertNoForbiddenImports(name, dir, allForbiddenFeatureImports.filter { it != ownPackagePrefix })
            assertNoForbiddenBuildTokens(name, File(dir, "build.gradle.kts"), forbiddenTokens)
            val ktFiles = File(dir, "src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
            for (kt in ktFiles) {
                val codeOnly = kt.readLines()
                    .filterNot { line ->
                        val t = line.trim()
                        t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
                    }
                    .joinToString("\n")
                assertFalse(
                    Regex("""\b(isSafe|getIsSafe)\b""").containsMatchIn(codeOnly),
                    "Forbidden isSafe boolean in ${kt.relativeTo(repoRoot)}",
                )
            }
        }
    }

    @Test
    fun `module dependency graph matches WP-10 ADR-016 16-module rules and has zero cycles`() {
        val modules = parseIncludedModules(File(repoRoot, "settings.gradle.kts"))
        val expectedModules = setOf(
            ":app",
            ":presentation",
            ":adapters:android",
            ":adapters:ai-runtime",
            ":adapters:persistence",
            ":features:perception",
            ":features:spatial-safety",
            ":features:voice",
            ":features:memory",
            ":features:navigation",
            ":features:agent",
            ":core:common",
            ":core:contracts",
            ":core:domain",
            ":core:coordination",
            ":core:application",
        )
        assertEquals(expectedModules, modules.toSet(), "settings.gradle.kts must declare all 16 WP-10 modules")

        val dependenciesByModule = modules.associateWith { module ->
            parseProjectDependencies(File(moduleDir(module), "build.gradle.kts"))
        }
        assertCoreModuleDependencies(dependenciesByModule)
        assertAdapterAndFeatureDependencies(dependenciesByModule)
        assertEquals(
            setOf(":core:common", ":core:domain", ":core:application"),
            dependenciesByModule[":presentation"],
            ":presentation must depend ONLY on :core:common, :core:domain, and :core:application",
        )
        assertNoForbiddenImports(
            ":presentation",
            moduleDir(":presentation"),
            listOf("com.wameed.vision.core.contracts.", "com.wameed.vision.features.", "com.wameed.vision.adapters."),
        )
        assertNoCycles(dependenciesByModule)
    }

    private fun assertCoreModuleDependencies(dependenciesByModule: Map<String, Set<String>>) {
        assertEquals(emptySet<String>(), dependenciesByModule[":core:common"])
        assertEquals(setOf(":core:common"), dependenciesByModule[":core:contracts"])
        assertEquals(setOf(":core:common"), dependenciesByModule[":core:domain"])
        assertEquals(
            setOf(":core:common", ":core:contracts", ":core:domain"),
            dependenciesByModule[":core:coordination"],
        )
        assertEquals(
            setOf(":core:common", ":core:domain", ":core:coordination"),
            dependenciesByModule[":core:application"],
        )
    }

    private fun assertAdapterAndFeatureDependencies(dependenciesByModule: Map<String, Set<String>>) {
        val coreBase = setOf(":core:common", ":core:contracts", ":core:domain", ":core:coordination")
        assertEquals(coreBase, dependenciesByModule[":adapters:android"])
        assertEquals(coreBase, dependenciesByModule[":adapters:ai-runtime"])
        assertEquals(coreBase, dependenciesByModule[":adapters:persistence"])
        assertEquals(coreBase, dependenciesByModule[":features:perception"])
        assertEquals(coreBase, dependenciesByModule[":features:spatial-safety"])
        assertEquals(coreBase, dependenciesByModule[":features:voice"])
        assertEquals(coreBase, dependenciesByModule[":features:memory"])
        assertEquals(coreBase, dependenciesByModule[":features:navigation"])
        assertEquals(coreBase, dependenciesByModule[":features:agent"])
    }

    @Test
    fun `android manifests do not grant INTERNET permission and gitignore excludes model binaries`() {
        val gitignore = File(repoRoot, ".gitignore").readText()
        assertTrue(gitignore.contains(".gradle/wameed-models/"), ".gitignore must exclude .gradle/wameed-models/")
        assertTrue(
            gitignore.contains("app/src/main/assets/models/"),
            ".gitignore must exclude app/src/main/assets/models/",
        )

        val libraryManifestPaths = listOf(
            "presentation/src/main/AndroidManifest.xml",
            "adapters/android/src/main/AndroidManifest.xml",
            "adapters/ai-runtime/src/main/AndroidManifest.xml",
            "adapters/persistence/src/main/AndroidManifest.xml",
        )
        for (manifestPath in libraryManifestPaths) {
            val manifestFile = File(repoRoot, manifestPath)
            assertTrue(manifestFile.exists(), "$manifestPath must exist")
            assertFalse(
                manifestFile.readText().contains("android.permission.INTERNET"),
                "$manifestPath must NOT declare android.permission.INTERNET",
            )
        }

        val appManifestFile = File(repoRoot, "app/src/main/AndroidManifest.xml")
        assertTrue(appManifestFile.exists(), "app/src/main/AndroidManifest.xml must exist")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(appManifestFile)
        val permissions = document.getElementsByTagName("uses-permission")
        for (i in 0 until permissions.length) {
            val attrs = permissions.item(i).attributes
            val name = attrs?.getNamedItem("android:name")?.nodeValue
            if (name == "android.permission.INTERNET") {
                val nodeAction = attrs.getNamedItem("tools:node")?.nodeValue
                assertEquals(
                    "remove",
                    nodeAction,
                    "app/src/main/AndroidManifest.xml may only reference INTERNET with tools:node=\"remove\"",
                )
            }
        }

        val mergedRelPath = "app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"
        val mergedManifest = File(repoRoot, mergedRelPath)
        if (mergedManifest.exists()) {
            assertFalse(
                mergedManifest.readText().contains("android.permission.INTERNET"),
                "Merged APK manifest must strip android.permission.INTERNET completely",
            )
        }
    }

    @Test
    fun `every module in settings gradle has non-empty README with required sections`() {
        val requiredSections = listOf(
            "Purpose & Ownership",
            "Structure",
            "Public API",
            "Allowed & Forbidden Dependencies",
            "Data Flow",
            "Lifecycle/Resources",
            "Error Handling",
            "Testing",
            "Extension/Replacement",
            "Constraints",
        )

        val targets = listOf(File(repoRoot, "README.md")) +
            parseIncludedModules(File(repoRoot, "settings.gradle.kts")).map { File(moduleDir(it), "README.md") }

        for (readme in targets) {
            assertTrue(readme.exists(), "Missing README.md at ${readme.relativeTo(repoRoot)}")
            val content = readme.readText()
            assertTrue(content.isNotBlank(), "README.md must not be empty at ${readme.relativeTo(repoRoot)}")

            for (section in requiredSections) {
                assertTrue(
                    content.contains("## $section"),
                    "README.md at ${readme.relativeTo(repoRoot)} is missing required section '## $section'",
                )
            }
        }
    }

    private fun assertNoForbiddenImports(
        module: String,
        moduleDir: File,
        forbiddenImportPrefixes: List<String>,
    ) {
        val buildPathSegment = "${File.separator}build${File.separator}"
        val ktFiles = moduleDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && !it.path.contains(buildPathSegment) }
            .toList()

        for (ktFile in ktFiles) {
            val imports = ktFile.readLines()
                .map { it.trim() }
                .filter { it.startsWith("import ") }
                .map { it.removePrefix("import ").trim() }

            for (imp in imports) {
                val violation = forbiddenImportPrefixes.firstOrNull { imp.startsWith(it) }
                assertFalse(
                    violation != null,
                    "Forbidden import '$imp' in $module (${ktFile.relativeTo(repoRoot)})",
                )
            }
        }
    }

    private fun assertNoForbiddenBuildTokens(
        module: String,
        buildFile: File,
        forbiddenBuildTokens: List<String>,
    ) {
        val buildScript = buildFile.readText()
        for (token in forbiddenBuildTokens) {
            assertFalse(
                buildScript.contains(token, ignoreCase = true),
                "Forbidden dependency/plugin token '$token' in $module/build.gradle.kts",
            )
        }
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir")).absoluteFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").exists() && File(current, "gradle/libs.versions.toml").exists()) {
                return current
            }
            current = current.parentFile
        }
        error("Unable to locate WAMEED-Vision repository root from ${System.getProperty("user.dir")}")
    }

    private fun moduleDir(modulePath: String): File {
        val relative = modulePath.removePrefix(":").replace(":", File.separator)
        return File(repoRoot, relative)
    }

    private fun parseIncludedModules(settingsFile: File): List<String> {
        val regex = Regex("""include\("([^"]+)"\)""")
        return regex.findAll(settingsFile.readText()).map { it.groupValues[1] }.toList()
    }

    private fun parseProjectDependencies(buildFile: File): Set<String> {
        val regex = Regex("""\b(?:implementation|api)\(\s*(?:testFixtures\()?project\("([^"]+)"\)""")
        return buildFile.readLines()
            .filterNot { it.trim().startsWith("testImplementation") }
            .flatMap { line -> regex.findAll(line).map { it.groupValues[1] }.toList() }
            .toSet()
    }

    private fun assertNoCycles(graph: Map<String, Set<String>>) {
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()

        fun dfs(node: String) {
            if (node in visited) return
            assertTrue(visiting.add(node), "Dependency cycle detected involving $node")
            for (dep in graph[node].orEmpty()) {
                dfs(dep)
            }
            visiting.remove(node)
            visited.add(node)
        }

        for (node in graph.keys) {
            dfs(node)
        }
    }

    private companion object {
        const val FOUR_SPACES = 4
    }
}
