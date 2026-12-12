package com.wameed.vision.core.application

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Verifies least-privilege CI workflow and pre-release governance in `.github/workflows/ci.yml`.
 */
class CiWorkflowGuardrailTest {

    private val repoRoot: File by lazy { locateRepoRoot() }

    @Test
    fun `ci workflow enforces read-only PR checks debug APK packaging and push-only prerelease`() {
        val ciFile = File(repoRoot, ".github/workflows/ci.yml")
        assertTrue(ciFile.exists(), ".github/workflows/ci.yml must exist")
        val content = ciFile.readText()

        assertTrue(content.contains("./gradlew clean build check"), "CI must run ./gradlew clean build check")
        assertTrue(
            content.contains("app/build/outputs/apk/debug/app-debug.apk"),
            "CI must validate built debug APK",
        )
        assertTrue(
            content.contains("WAMEED-Vision-pre."),
            "CI must package uniquely named pre-release debug APK",
        )
        assertTrue(content.contains("needs: build-and-check"), "publish-prerelease must depend on build-and-check")
        assertTrue(
            content.contains("if: github.event_name == 'push' && github.ref == 'refs/heads/main'"),
            "publish-prerelease must run exclusively on push to main",
        )
        assertTrue(content.contains("--prerelease"), "Automated releases must be marked --prerelease")
        assertTrue(content.contains("P3-OD-01"), "Pre-release notes must keep open gates P3-OD-01..P3-OD-14 explicit")
        assertTrue(content.contains("P3-OD-14"), "Pre-release notes must keep open gates P3-OD-01..P3-OD-14 explicit")
    }

    @Test
    fun `ci workflow uses least-privilege GITHUB_TOKEN and contains zero hardcoded tokens`() {
        val ciFile = File(repoRoot, ".github/workflows/ci.yml")
        val lines = ciFile.readLines()
        val jobsIndex = lines.indexOfFirst { it.trim() == "jobs:" }
        assertTrue(jobsIndex > 0, "CI file must contain jobs:")

        val topLevelBlock = lines.subList(0, jobsIndex).joinToString("\n")
        assertTrue(topLevelBlock.contains("permissions:"), "Top-level least-privilege permissions required")
        assertTrue(topLevelBlock.contains("contents: read"), "Top-level permissions must restrict contents to read")
        assertFalse(topLevelBlock.contains("contents: write"), "Top-level permissions must NOT grant contents: write")

        val publishIndex = lines.indexOfFirst { it.trim() == "publish-prerelease:" }
        assertTrue(publishIndex > jobsIndex, "publish-prerelease job must exist")
        val buildBlock = lines.subList(jobsIndex, publishIndex).joinToString("\n")
        val publishBlock = lines.subList(publishIndex, lines.size).joinToString("\n")

        assertFalse(buildBlock.contains("contents: write"), "build-and-check must stay read-only")
        assertTrue(publishBlock.contains("contents: write"), "publish-prerelease must scope contents: write")
        assertTrue(publishBlock.contains("GH_TOKEN: \${{ secrets.GITHUB_TOKEN }}"), "Must use built-in GITHUB_TOKEN")

        val fullText = ciFile.readText()
        FORBIDDEN_SECRET_PREFIXES.forEach { prefix ->
            assertFalse(fullText.contains(prefix), "Hardcoded credential prefix '$prefix' forbidden in ci.yml")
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

    private companion object {
        val FORBIDDEN_SECRET_PREFIXES = listOf("ghp_", "github_pat_", "gho_", "ghu_", "ghs_", "ghr_")
    }
}
