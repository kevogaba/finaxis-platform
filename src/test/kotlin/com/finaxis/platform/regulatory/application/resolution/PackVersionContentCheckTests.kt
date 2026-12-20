package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import com.finaxis.platform.regulatory.application.packs.PackVersionStoredParameters
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLog
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLogEntry
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The content check's decision H, in its order, against in-memory parameter and log stores (#510).
 * The version's digest is taken over the judged `TIER3A` set, as approval takes it.
 */
class PackVersionContentCheckTests {
    private val pack =
        RegulatoryPack(
            id = uuidV7(),
            packCode = "XK-R510P-TIER3A",
            marketCode = "XK",
            regulator = "R510P",
            licenceClass = "TIER3A",
            name = "Content check pack",
            status = RegulatoryPackStatus.ACTIVE,
            rowVersion = 0,
        )
    private val validated: List<ValidatedParameter> = PolicyParameterSets.validated("TIER3A")
    private val digest = PackVersionDigest.of(pack.packCode, 1, EFFECTIVE_FROM, validated)
    private val version = approvedVersion(contentDigest = digest, parameterRevision = 1)

    @Test
    fun `a consistent version is verified with its parameters`() {
        val verdict = check(version, approvals = listOf(approve(digest = digest, revision = 1)))

        val verified = assertIs<ContentVerdict.Verified>(verdict)
        assertEquals(
            validated.map { it.parameterKey }.sorted(),
            verified.parameters.map { it.parameterKey }.sorted(),
        )
    }

    @Test
    fun `a digest that differs from the recomputed one is DIGEST`() {
        val other = "b".repeat(64)
        val tampered = version.copy(contentDigest = other)

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.DIGEST),
            check(tampered, approvals = listOf(approve(digest = other, revision = 1))),
        )
    }

    @Test
    fun `a missing digest is DIGEST`() {
        val unsigned = version.copy(contentDigest = null)

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.DIGEST),
            check(unsigned, approvals = listOf(approve(digest = digest, revision = 1))),
        )
    }

    @Test
    fun `no APPROVE row is APPROVAL_RECORD_MISSING`() {
        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_RECORD_MISSING),
            check(version, approvals = emptyList()),
        )
    }

    @Test
    fun `two APPROVE rows are APPROVAL_RECORD_AMBIGUOUS`() {
        val approvals =
            listOf(
                approve(digest = digest, revision = 1),
                approve(digest = digest, revision = 1),
            )

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_RECORD_AMBIGUOUS),
            check(version, approvals = approvals),
        )
    }

    @Test
    fun `an APPROVE row with another digest is APPROVAL_DIGEST`() {
        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_DIGEST),
            check(version, approvals = listOf(approve(digest = "c".repeat(64), revision = 1))),
        )
    }

    @Test
    fun `an APPROVE row wrong in both digest and revision is APPROVAL_DIGEST`() {
        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_DIGEST),
            check(version, approvals = listOf(approve(digest = "c".repeat(64), revision = 2))),
        )
    }

    @Test
    fun `an APPROVE row with no digest is APPROVAL_DIGEST`() {
        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_DIGEST),
            check(version, approvals = listOf(approve(digest = null, revision = 1))),
        )
    }

    @Test
    fun `an APPROVE row with another revision is APPROVAL_REVISION`() {
        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_REVISION),
            check(version, approvals = listOf(approve(digest = digest, revision = 2))),
        )
    }

    @Test
    fun `an APPROVE row with no revision is APPROVAL_REVISION`() {
        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_REVISION),
            check(version, approvals = listOf(approve(digest = digest, revision = null))),
        )
    }

    @Test
    fun `DIGEST is reported before the approval record`() {
        val other = "d".repeat(64)

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.DIGEST),
            check(version.copy(contentDigest = other), approvals = emptyList()),
        )
    }

    @Test
    fun `a stored value nested too deep to canonicalise is DIGEST, not an exception`() {
        val deep = "[".repeat(OVER_DEEP) + "]".repeat(OVER_DEEP)

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.DIGEST),
            check(
                version,
                approvals = listOf(approve(digest = digest, revision = 1)),
                storedValues = mapOf(validated.first().parameterKey to deep),
            ),
        )
    }

    /**
     * Runs the check over [approvals] (the version's log rows) and the judged parameters, where
     * [storedValues] replaces the stored value of each key it names.
     */
    private fun check(
        candidate: RegulatoryPackVersion,
        approvals: List<RegulatoryPackVersionTransitionLogEntry>,
        storedValues: Map<String, String> = emptyMap(),
    ): ContentVerdict {
        val parameters = PackVersionStoredParameters(FakeParameters(candidate, storedValues))
        val log = FakeLog(approvals)
        return PackVersionContentCheck(parameters, log).check(candidate, pack)
    }

    private fun approve(
        digest: String?,
        revision: Int?,
    ): RegulatoryPackVersionTransitionLogEntry {
        val fields =
            buildList {
                digest?.let { add("\"contentDigest\":\"$it\"") }
                revision?.let { add("\"parameterRevision\":$it") }
            }
        return RegulatoryPackVersionTransitionLogEntry(
            id = uuidV7(),
            packVersionId = version.id,
            transitionName = APPROVE,
            statusFrom = "PENDING_APPROVAL",
            statusTo = "APPROVED",
            reason = null,
            metadataJson = fields.joinToString(prefix = "{", postfix = "}"),
            createdAt = OffsetDateTime.parse("2049-01-01T00:00:00Z"),
            createdBy = CHECKER,
        )
    }

    private fun approvedVersion(
        contentDigest: String,
        parameterRevision: Int,
    ) = RegulatoryPackVersion(
        id = uuidV7(),
        packId = pack.id,
        versionNumber = 1,
        status = RegulatoryPackVersionStatus.APPROVED,
        statusReason = null,
        effectiveFrom = EFFECTIVE_FROM,
        effectiveTo = null,
        changeSummary = "Summary",
        parameterRevision = parameterRevision,
        contentDigest = contentDigest,
        proposedBy = MAKER,
        submittedBy = MAKER,
        submittedAt = OffsetDateTime.parse("2048-12-01T00:00:00Z"),
        approvedBy = CHECKER,
        approvedAt = OffsetDateTime.parse("2049-01-01T00:00:00Z"),
        rowVersion = 3,
    )

    /** The judged parameters of [version] as rows at its revision. */
    private inner class FakeParameters(
        private val version: RegulatoryPackVersion,
        private val storedValues: Map<String, String>,
    ) : RegulatoryParameterStore {
        override fun insertAll(
            parameters: List<NewRegulatoryParameter>,
        ): List<RegulatoryParameter> = error("The content check reads only")

        override fun findByRevision(
            packVersionId: UUID,
            parameterRevision: Int,
        ): List<RegulatoryParameter> =
            validated
                .filter { parameterRevision == version.parameterRevision }
                .map {
                    RegulatoryParameter(
                        id = uuidV7(),
                        packVersionId = packVersionId,
                        parameterRevision = parameterRevision,
                        parameterKey = it.parameterKey,
                        valueType = it.valueType,
                        valueJson = storedValues[it.parameterKey] ?: it.canonicalValueJson,
                        sourceCitation = it.sourceCitation,
                        createdAt = OffsetDateTime.parse("2048-12-01T00:00:00Z"),
                        createdBy = MAKER,
                    )
                }
    }

    /** The version's log rows, as the check reads them. */
    private class FakeLog(
        private val rows: List<RegulatoryPackVersionTransitionLogEntry>,
    ) : RegulatoryPackVersionTransitionLog {
        override fun listForVersion(
            packVersionId: UUID,
        ): List<RegulatoryPackVersionTransitionLogEntry> = rows
    }

    private companion object {
        val EFFECTIVE_FROM: LocalDate = LocalDate.of(2049, 1, 1)

        /** Deeper than Jackson's default nesting limit (1000), so the reader refuses it. */
        const val OVER_DEEP = 1500
        const val APPROVE = "APPROVE"
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
    }
}
