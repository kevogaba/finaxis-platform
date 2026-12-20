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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The load's own telemetry (#510, Q-H). A verified revision that fails to decode is counted as a
 * load `error`, refused with the key named, and cached nowhere. The planted revision carries a
 * value type the catalogue does not give its key, and its digest and approval are recomputed over
 * that content. So the content check verifies it, and only the decoder refuses it: the drift a
 * catalogue type change would cause.
 */
class PolicySnapshotLoaderTests {
    private val registry = SimpleMeterRegistry()
    private val telemetry =
        RegulatoryPolicyTelemetry(registry, Clock.fixed(INSTANT, ZoneOffset.UTC))

    @Test
    fun `a verified revision that decodes is cached and counted verified`() {
        val cache = PolicySnapshotCache()
        val loader = loader(cache, validated, version)

        val snapshot = loader.snapshotOf(version, pack)

        assertEquals(version.id, snapshot.packVersionId)
        assertEquals(1, cache.size())
        assertEquals(1.0, count("verified"))
        assertEquals(0.0, count("error"))
    }

    @Test
    fun `a verified revision that does not decode is counted as a load error and refused`() {
        val planted = plantedFirstType()
        val plantedVersion = approvedVersion(planted)
        val cache = PolicySnapshotCache()
        val loader = loader(cache, planted, plantedVersion)

        val failure =
            assertFailsWith<IllegalStateException> { loader.snapshotOf(plantedVersion, pack) }

        assertTrue(failure.message.orEmpty().contains(planted.first().parameterKey))
        assertEquals(0, cache.size())
        assertEquals(1.0, count("error"))
        assertEquals(0.0, count("verified"))
    }

    /**
     * A loader whose check reads [rows] as [candidate]'s revision, with one `APPROVE` row whose
     * digest and revision are those of [rows].
     */
    private fun loader(
        cache: PolicySnapshotCache,
        rows: List<ValidatedParameter>,
        candidate: RegulatoryPackVersion,
    ): PolicySnapshotLoader {
        val digest = PackVersionDigest.of(pack.packCode, 1, EFFECTIVE_FROM, rows)
        val approval =
            RegulatoryPackVersionTransitionLogEntry(
                id = uuidV7(),
                packVersionId = candidate.id,
                transitionName = APPROVE,
                statusFrom = "PENDING_APPROVAL",
                statusTo = "APPROVED",
                reason = null,
                metadataJson = "{\"contentDigest\":\"$digest\",\"parameterRevision\":1}",
                createdAt = OffsetDateTime.parse("2049-01-01T00:00:00Z"),
                createdBy = CHECKER,
            )
        val check =
            PackVersionContentCheck(
                PackVersionStoredParameters(FakeParameters(rows)),
                FakeLog(listOf(approval)),
            )
        return PolicySnapshotLoader(cache, check, telemetry)
    }

    /** The first catalogue parameter with its stored value type changed to another type. */
    private fun plantedFirstType(): List<ValidatedParameter> {
        val first = validated.first()
        val other =
            if (first.valueType == RegulatoryParameterValueType.BOOLEAN) {
                RegulatoryParameterValueType.INTEGER
            } else {
                RegulatoryParameterValueType.BOOLEAN
            }
        return listOf(first.copy(valueType = other)) + validated.drop(1)
    }

    private fun approvedVersion(rows: List<ValidatedParameter>) =
        RegulatoryPackVersion(
            id = uuidV7(),
            packId = pack.id,
            versionNumber = 1,
            status = RegulatoryPackVersionStatus.APPROVED,
            statusReason = null,
            effectiveFrom = EFFECTIVE_FROM,
            effectiveTo = null,
            changeSummary = "Summary",
            parameterRevision = 1,
            contentDigest = PackVersionDigest.of(pack.packCode, 1, EFFECTIVE_FROM, rows),
            proposedBy = MAKER,
            submittedBy = MAKER,
            submittedAt = OffsetDateTime.parse("2048-12-01T00:00:00Z"),
            approvedBy = CHECKER,
            approvedAt = OffsetDateTime.parse("2049-01-01T00:00:00Z"),
            rowVersion = 3,
        )

    private fun count(outcome: String): Double =
        registry
            .find(CHECKS)
            .tags("source", "load", "outcome", outcome, "reason", "none")
            .counter()
            ?.count()
            ?: 0.0

    /** The revision's rows, read back as the store returns them. */
    private class FakeParameters(
        private val rows: List<ValidatedParameter>,
    ) : RegulatoryParameterStore {
        override fun insertAll(
            parameters: List<NewRegulatoryParameter>,
        ): List<RegulatoryParameter> = error("The load reads only")

        override fun findByRevision(
            packVersionId: UUID,
            parameterRevision: Int,
        ): List<RegulatoryParameter> =
            rows.map {
                RegulatoryParameter(
                    id = uuidV7(),
                    packVersionId = packVersionId,
                    parameterRevision = parameterRevision,
                    parameterKey = it.parameterKey,
                    valueType = it.valueType,
                    valueJson = it.canonicalValueJson,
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
        val INSTANT: Instant = Instant.parse("2049-03-04T05:06:07Z")
        val EFFECTIVE_FROM: LocalDate = LocalDate.of(2049, 1, 1)
        val MAKER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a510")
        val CHECKER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000c510")
        const val APPROVE = "APPROVE"
        const val CHECKS = "finaxis.regulatory.content_check.checks"

        val validated: List<ValidatedParameter> = PolicyParameterSets.validated("TIER3A")

        val pack =
            RegulatoryPack(
                id = uuidV7(),
                packCode = "XK-R510P-TIER3A",
                marketCode = "XK",
                regulator = "R510P",
                licenceClass = "TIER3A",
                name = "Load telemetry pack",
                status = RegulatoryPackStatus.ACTIVE,
                rowVersion = 0,
            )

        val version: RegulatoryPackVersion =
            RegulatoryPackVersion(
                id = uuidV7(),
                packId = pack.id,
                versionNumber = 1,
                status = RegulatoryPackVersionStatus.APPROVED,
                statusReason = null,
                effectiveFrom = EFFECTIVE_FROM,
                effectiveTo = null,
                changeSummary = "Summary",
                parameterRevision = 1,
                contentDigest = PackVersionDigest.of(pack.packCode, 1, EFFECTIVE_FROM, validated),
                proposedBy = MAKER,
                submittedBy = MAKER,
                submittedAt = OffsetDateTime.parse("2048-12-01T00:00:00Z"),
                approvedBy = CHECKER,
                approvedAt = OffsetDateTime.parse("2049-01-01T00:00:00Z"),
                rowVersion = 3,
            )
    }
}
