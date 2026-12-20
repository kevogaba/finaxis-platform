package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The metadata allow-list of the pack-version audit rows (#509, decision M): a caller key outside
 * it, a `packId`, or a value that is not a number or an identifier is refused before any row is
 * written, so no free text or digest reaches `audit_event` and no caller overwrites `packId`.
 */
class PackVersionAuditTests {
    private val saved = mutableListOf<AuditEvent>()
    private val audit = PackVersionAudit(AuditService({ saved += it }, Clock.systemUTC()))
    private val version =
        RegulatoryPackVersion(
            id = uuidV7(),
            packId = uuidV7(),
            versionNumber = 1,
            status = RegulatoryPackVersionStatus.DRAFT,
            statusReason = null,
            effectiveFrom = LocalDate.of(2043, 1, 1),
            effectiveTo = null,
            changeSummary = "summary",
            parameterRevision = 1,
            contentDigest = null,
            proposedBy = uuidV7(),
            submittedBy = null,
            submittedAt = null,
            approvedBy = null,
            approvedAt = null,
            rowVersion = 0,
        )

    @Test
    fun `a key outside the allow-list is refused and nothing is written`() {
        assertFailsWith<IllegalArgumentException> {
            record(mapOf("contentDigest" to "a".repeat(64)))
        }

        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a packId or a string value is refused and allowed keys pass`() {
        assertFailsWith<IllegalArgumentException> { record(mapOf("packId" to uuidV7())) }
        assertFailsWith<IllegalArgumentException> { record(mapOf("versionNumber" to "1")) }
        assertTrue(saved.isEmpty())

        record(mapOf("versionNumber" to 1, "parameterCount" to 3, "reasonLength" to 12))

        assertEquals(1, saved.size)
        assertEquals(version.packId.toString(), saved.single().metadata["packId"])
    }

    private fun record(metadata: Map<String, Any?>) {
        audit.transition(
            actorId = uuidV7(),
            version = version,
            transition = RegulatoryPackVersionTransition.PROPOSE,
            from = RegulatoryPackVersionStatus.DRAFT,
            metadata = metadata,
        )
    }
}
