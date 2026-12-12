package com.wameed.vision.core.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Automated WP-00 governance, ADR, open-decision, and traceability validation tests.
 */
class GovernanceAndTraceabilityTest {

    private val repoRoot: File by lazy { locateRepoRoot() }

    @Test
    fun `traceability csv contains exact 117 canonical IDs with zero duplicates or gaps`() {
        val csvFile = File(repoRoot, "docs/testing/traceability.csv")
        assertTrue(csvFile.exists(), "docs/testing/traceability.csv must exist")

        val lines = csvFile.readLines().filter { it.isNotBlank() }
        assertTrue(lines.size > 1, "traceability.csv must contain header and data rows")

        val expectedHeader = listOf(
            "id",
            "category",
            "title",
            "owning_logical_components",
            "work_package",
            "test_layer",
            "test_id",
            "evidence_artifact",
            "status",
        )
        assertEquals(expectedHeader, parseCsvLine(lines.first()))

        val dataRows = lines.drop(1).map { parseCsvLine(it) }
        assertEquals(EXPECTED_TOTAL_ROWS, dataRows.size, "Expected exactly 117 traceability rows")

        val allowedStatuses = setOf(
            "NOT_STARTED",
            "IN_PROGRESS",
            "CONTRACT_VERIFIED",
            "VERIFIED_IN_CORE",
            "VERIFIED_IN_HOST",
            "HOST_VERIFIED_DEVICE_PENDING",
            "PASSED",
        )
        for ((index, row) in dataRows.withIndex()) {
            assertEquals(expectedHeader.size, row.size, "Row ${index + 2} must have ${expectedHeader.size} columns")
            assertTrue(row[0].isNotBlank(), "Row ${index + 2} has blank id")
            assertTrue(row[2].isNotBlank(), "Row ${index + 2} has blank title")
            assertTrue(row[3].isNotBlank(), "Row ${index + 2} has blank owning_logical_components")
            assertTrue(row[4].isNotBlank(), "Row ${index + 2} has blank work_package")
            assertTrue(row[8] in allowedStatuses, "Unexpected status '${row[8]}' for ${row[0]}")
            if (row[0].startsWith("FR-") || row[0].startsWith("AT-") || row[0].startsWith("SC-")) {
                assertFalse(row[8] == "PASSED", "${row[0]} must not be marked PASSED before device/E2E gates")
            }
        }
        assertWp02AndWp03TraceabilityStatuses(dataRows.associateBy { it[0] })

        val ids = dataRows.map { it[0] }
        val uniqueIds = ids.toSet()
        assertEquals(ids.size, uniqueIds.size, "Duplicate IDs found in traceability.csv")

        val expectedIds = buildExpectedTraceabilityIds()
        assertEquals(expectedIds.size, EXPECTED_TOTAL_ROWS)
        assertEquals(expectedIds - uniqueIds, emptySet<String>(), "Missing canonical IDs in traceability.csv")
        assertEquals(uniqueIds - expectedIds, emptySet<String>(), "Unexpected extra IDs in traceability.csv")
    }

    @Test
    fun `adr index and individual ADR files cover ADR-001 through ADR-016`() {
        val decisionsDir = File(repoRoot, "docs/decisions")
        val indexFile = File(decisionsDir, "ADR-INDEX.md")
        assertTrue(indexFile.exists(), "docs/decisions/ADR-INDEX.md must exist")
        val indexContent = indexFile.readText()

        val mdFiles = decisionsDir.listFiles { file -> file.isFile && file.extension == "md" }.orEmpty()
        for (num in 1..ADR_COUNT) {
            val adrId = "ADR-${num.toString().padStart(THREE_DIGITS, '0')}"
            assertTrue(indexContent.contains(adrId), "$adrId missing from ADR-INDEX.md")
            val matchingFile = mdFiles.firstOrNull { it.name.startsWith("$adrId-") || it.name == "$adrId.md" }
            assertTrue(matchingFile != null, "Missing individual file for $adrId under docs/decisions")
            assertTrue(matchingFile!!.readText().isNotBlank(), "$adrId file must not be blank")
        }
    }

    @Test
    fun `open decisions records P3-OD-01 through P3-OD-14 and Gradle Module Count`() {
        val openDecisionsFile = File(repoRoot, "docs/implementation/OPEN_DECISIONS.md")
        assertTrue(openDecisionsFile.exists(), "docs/implementation/OPEN_DECISIONS.md must exist")
        val content = openDecisionsFile.readText()

        assertTrue(content.contains("Gradle Module Count"), "OPEN_DECISIONS.md must record Gradle Module Count")
        for (num in 1..OPEN_DECISION_COUNT) {
            val odId = "P3-OD-${num.toString().padStart(TWO_DIGITS, '0')}"
            assertTrue(content.contains(odId), "$odId missing from OPEN_DECISIONS.md")
        }
    }

    @Test
    fun `required WP-00 governance files exist and LICENSE remains deferred`() {
        val requiredFiles = listOf(
            "CONTRIBUTING.md",
            "SECURITY.md",
            "docs/product/PRS_BASELINE_SUMMARY.md",
            "docs/architecture/MODULE_OWNERSHIP_MAP.md",
            "docs/decisions/CHANGE_REQUEST_TEMPLATE.md",
            "docs/contracts/README.md",
            "docs/model-registry/README.md",
            "docs/model-registry/MANIFEST_SCHEMA.md",
            "docs/testing/DEFINITION_OF_DONE.md",
            "docs/security-privacy/THREAT_MODEL_BASELINE.md",
            "docs/implementation/RISK_REGISTER.md",
            "docs/model-registry/MODEL_LIFECYCLE_AND_SWAP_GUIDE.md",
            "docs/architecture/SYSTEM_CATALOG.md",
            "docs/security-privacy/SBOM_BASELINE.md",
            "docs/testing/RELEASE_READINESS_AND_DEVICE_GATES.md",
        )

        for (relativePath in requiredFiles) {
            val file = File(repoRoot, relativePath)
            assertTrue(file.exists() && file.readText().isNotBlank(), "Missing or empty governance file: $relativePath")
        }

        val licenseFile = File(repoRoot, "LICENSE")
        assertFalse(licenseFile.exists(), "LICENSE must NOT be created while P3-OD-11 remains open")
    }

    private fun assertWp02AndWp03TraceabilityStatuses(rowsById: Map<String, List<String>>) {
        val wp02CoreVerifiedIds = setOf("P2-INT-009", "P2-INT-018", "P2-INT-019", "P2-INT-024")
        val hostVerifiedPendingIds = setOf(
            "FR-001", "FR-002", "FR-003", "FR-004", "FR-005", "FR-006", "FR-007", "FR-008",
            "FR-009", "FR-010", "FR-011", "FR-012", "FR-013", "FR-014", "FR-015", "FR-016",
            "FR-017", "FR-018", "FR-019", "FR-020", "FR-021", "FR-022", "FR-023",
            "FR-024", "FR-025", "FR-026", "FR-027", "FR-028", "FR-029", "FR-030", "FR-031",
            "FR-032", "FR-033", "FR-034", "FR-035", "FR-036", "FR-037", "FR-038", "FR-039",
            "FR-040", "FR-041",
            "FR-042", "FR-043", "FR-044", "FR-045", "FR-046", "FR-047", "FR-048", "FR-049",
            "FR-050", "FR-051", "FR-052", "FR-053",
            "FR-054", "FR-055", "FR-056", "FR-057", "FR-058",
            "FR-059", "FR-060", "FR-061", "FR-062", "FR-063", "FR-064", "FR-065", "FR-066", "FR-067",
            "SC-01", "SC-02", "SC-03", "SC-04", "SC-05", "SC-06", "SC-07", "SC-08", "SC-09",
            "SC-10", "SC-11", "SC-12",
            "AT-01", "AT-02", "AT-03", "AT-04", "AT-05", "AT-06", "AT-07", "AT-08", "AT-09", "AT-10",
            "AT-11", "AT-12", "AT-13", "AT-14",
            "P2-INT-002", "P2-INT-006", "P2-INT-016", "P2-INT-017",
        )
        val hostOnlyVerifiedIds = setOf(
            "P2-INT-007", "P2-INT-008", "P2-INT-001", "P2-INT-003", "P2-INT-004", "P2-INT-005",
            "P2-INT-011", "P2-INT-010", "P2-INT-012", "P2-INT-013", "P2-INT-014", "P2-INT-015",
            "P2-INT-020", "P2-INT-021", "P2-INT-022", "P2-INT-023",
        )
        for (verifiedId in wp02CoreVerifiedIds) {
            val row = rowsById[verifiedId] ?: error("Missing $verifiedId in traceability.csv")
            assertEquals("VERIFIED_IN_CORE", row[8], "$verifiedId must be VERIFIED_IN_CORE in WP-02")
            assertFalse(row[6] == "PENDING" || row[6].isBlank(), "$verifiedId must record exact test_id")
            assertFalse(row[7] == "PENDING" || row[7].isBlank(), "$verifiedId must record evidence_artifact")
        }
        for (hostOnlyId in hostOnlyVerifiedIds) {
            val row = rowsById[hostOnlyId] ?: error("Missing $hostOnlyId in traceability.csv")
            assertEquals("VERIFIED_IN_HOST", row[8], "$hostOnlyId must be VERIFIED_IN_HOST in WP-04")
            assertFalse(row[6] == "PENDING" || row[6].isBlank(), "$hostOnlyId must record exact test_id")
            assertFalse(row[7] == "PENDING" || row[7].isBlank(), "$hostOnlyId must record evidence_artifact")
        }
        for (hostId in hostVerifiedPendingIds) {
            val row = rowsById[hostId] ?: error("Missing $hostId in traceability.csv")
            assertEquals("HOST_VERIFIED_DEVICE_PENDING", row[8], "$hostId must be HOST_VERIFIED_DEVICE_PENDING")
            assertFalse(row[6] == "PENDING" || row[6].isBlank(), "$hostId must record exact test_id")
            assertFalse(row[7] == "PENDING" || row[7].isBlank(), "$hostId must record evidence_artifact")
        }
    }

    private fun buildExpectedTraceabilityIds(): Set<String> {
        val frIds = (1..FR_COUNT).map { "FR-${it.toString().padStart(THREE_DIGITS, '0')}" }
        val scIds = (1..SC_COUNT).map { "SC-${it.toString().padStart(TWO_DIGITS, '0')}" }
        val atIds = (1..AT_COUNT).map { "AT-${it.toString().padStart(TWO_DIGITS, '0')}" }
        val intIds = (1..INT_COUNT).map { "P2-INT-${it.toString().padStart(THREE_DIGITS, '0')}" }
        return (frIds + scIds + atIds + intIds).toSet()
    }

    private fun parseCsvLine(line: String): List<String> {
        val fields = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    current.append('"')
                    i++
                }
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    fields.add(current.toString())
                    current.clear()
                }
                else -> current.append(ch)
            }
            i++
        }
        fields.add(current.toString())
        return fields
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
        const val FR_COUNT = 67
        const val SC_COUNT = 12
        const val AT_COUNT = 14
        const val INT_COUNT = 24
        const val EXPECTED_TOTAL_ROWS = FR_COUNT + SC_COUNT + AT_COUNT + INT_COUNT
        const val ADR_COUNT = 16
        const val OPEN_DECISION_COUNT = 14
        const val TWO_DIGITS = 2
        const val THREE_DIGITS = 3
    }
}
