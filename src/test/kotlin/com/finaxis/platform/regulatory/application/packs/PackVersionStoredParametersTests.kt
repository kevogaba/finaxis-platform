package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The stored revision and the catalogue's judgement of it agree for every value type the catalogue
 * has (#509, decisions G and H). #510 recomputes a digest from
 * [PackVersionStoredParameters.revision] without the catalogue, so the two must be the same text,
 * digest for digest, whatever the type.
 *
 * One pack carries every catalogue key that has a sample, first accepted value each, as a
 * `TIER3A` version (extra keys beyond the class's own are accepted). The v1 keys use nine value
 * types; `INTEGER` and `DECIMAL` are storage types no v1 key carries, so no catalogue judgement of
 * them exists to compare with. Its stored rows are the
 * catalogue's canonical output written as PostgreSQL's `jsonb` reads it back (a space after each
 * `,` and `:`), which the stored reader canonicalises.
 */
class PackVersionStoredParametersTests {
    private val versionId: UUID = UUID.fromString("7a509000-0000-4000-8000-000000000001")
    private val effectiveFrom: LocalDate = LocalDate.of(2041, 1, 1)

    @Test
    fun `the stored revision and the validated one give one text and digest for every type`() {
        val accepted =
            RegulatoryParameterCatalog.checkVersion(LICENCE, everyKey()).requireValid()
        assertEquals(
            RegulatoryParameterCatalog.definitions.map { it.valueType }.toSet(),
            accepted.map { it.valueType }.toSet(),
            "the one pack must exercise every value type a catalogue key carries",
        )
        val pack = pack()
        val version = version()
        val rows =
            accepted.map {
                parameterRow(
                    it.parameterKey,
                    it.valueType,
                    jsonbReads(it.canonicalValueJson),
                    it.sourceCitation,
                )
            }
        val stored = PackVersionStoredParameters(FixedRevisionStore(rows))

        val revision = stored.revision(version)
        val validated = stored.validated(version, pack)

        assertEquals(validated, revision)
        assertEquals(digest(pack, version, validated), digest(pack, version, revision))
    }

    @Test
    fun `a stored value read back with jsonb spacing is canonicalised to the catalogue's text`() {
        val accepted =
            RegulatoryParameterCatalog
                .checkVersion(
                    RegulatoryLicenceClasses.TIER3A,
                    CatalogueSamples.validVersion(RegulatoryLicenceClasses.TIER3A),
                ).requireValid()
        val money = accepted.single { it.valueType == RegulatoryParameterValueType.MONEY }
        val spaced = jsonbReads(money.canonicalValueJson)
        assertTrue(spaced != money.canonicalValueJson, "the fixture must carry a comma or a colon")

        val stored =
            PackVersionStoredParameters(
                FixedRevisionStore(
                    listOf(
                        parameterRow(
                            money.parameterKey,
                            money.valueType,
                            spaced,
                            money.sourceCitation,
                        ),
                    ),
                ),
            )

        assertEquals(
            money.canonicalValueJson,
            stored.revision(version()).single().canonicalValueJson,
        )
    }

    private fun digest(
        pack: RegulatoryPack,
        version: RegulatoryPackVersion,
        parameters: List<ValidatedParameter>,
    ): String =
        PackVersionDigest.of(pack.packCode, version.versionNumber, effectiveFrom, parameters)

    private fun version(): RegulatoryPackVersion =
        RegulatoryPackVersion(
            id = versionId,
            packId = PACK_ID,
            versionNumber = 1,
            status = RegulatoryPackVersionStatus.DRAFT,
            statusReason = null,
            effectiveFrom = effectiveFrom,
            effectiveTo = null,
            changeSummary = "Stored revision digest fixture",
            parameterRevision = 1,
            contentDigest = null,
            proposedBy = ACTOR,
            submittedBy = null,
            submittedAt = null,
            approvedBy = null,
            approvedAt = null,
            rowVersion = 0,
        )

    /** Every catalogue key that has a sample, each with its first accepted value. */
    private fun everyKey(): List<ProposedParameter> =
        RegulatoryParameterCatalog.definitions.mapNotNull { definition ->
            CatalogueSamples.samples.firstOrNull { it.key == definition.key }?.let { sample ->
                ProposedParameter(definition.key, null, sample.accepted.first(), sample.citation)
            }
        }

    private fun pack(): RegulatoryPack =
        RegulatoryPack(
            id = PACK_ID,
            packCode = "XA-R509-$LICENCE",
            marketCode = "XA",
            regulator = "R509",
            licenceClass = LICENCE,
            name = "Stored digest fixture",
            status = RegulatoryPackStatus.ACTIVE,
            rowVersion = 0,
        )

    private fun parameterRow(
        key: String,
        type: RegulatoryParameterValueType,
        valueJson: String,
        citation: String,
    ): RegulatoryParameter =
        RegulatoryParameter(
            id = uuidV7(),
            packVersionId = versionId,
            parameterRevision = 1,
            parameterKey = key,
            valueType = type,
            valueJson = valueJson,
            sourceCitation = citation,
            createdAt = OffsetDateTime.parse("2041-01-01T00:00:00Z"),
            createdBy = ACTOR,
        )

    /** The jsonb text PostgreSQL returns for [canonical]: a space after each `,` and `:`. */
    private fun jsonbReads(canonical: String): String {
        val out = StringBuilder()
        var inString = false
        var escaped = false
        for (c in canonical) {
            out.append(c)
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && (c == ',' || c == ':') -> out.append(' ')
            }
        }
        return out.toString()
    }

    /** A store that holds one revision's rows and answers as the port does, sorted by key. */
    private class FixedRevisionStore(
        private val rows: List<RegulatoryParameter>,
    ) : RegulatoryParameterStore {
        override fun insertAll(
            parameters: List<NewRegulatoryParameter>,
        ): List<RegulatoryParameter> = throw UnsupportedOperationException("the fixture only reads")

        override fun findByRevision(
            packVersionId: UUID,
            parameterRevision: Int,
        ): List<RegulatoryParameter> =
            rows
                .filter {
                    it.packVersionId == packVersionId && it.parameterRevision == parameterRevision
                }.sortedBy { it.parameterKey }
    }

    private companion object {
        const val LICENCE = RegulatoryLicenceClasses.TIER3A
        val PACK_ID: UUID = UUID.fromString("7a509000-0000-4000-8000-000000000002")
        val ACTOR: UUID = UUID.fromString("7a509000-0000-4000-8000-000000000003")
    }
}
