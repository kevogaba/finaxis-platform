package com.finaxis.platform.regulatory.seed

import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.CitationForm
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDiff
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The version 2 seed on its own (readiness follow-up 3, Task 3.1): the digests are the ones
 * `PackVersionDigest` gives, the catalogue accepts each pack, version 2 differs from version 1 by
 * exactly `weekend_days`, and the weekend is canonical and cited as a decision. No Spring context
 * and no database.
 */
class RegulatoryPackSeedV2DefinitionTests {
    private val packs = RegulatoryPackSeedV2.packs

    @Test
    fun `the four packs of version 2 are the four of version 1, in the same order`() {
        assertEquals(RegulatoryPackSeedV1.packs.map { it.packCode }, packs.map { it.packCode })
        assertEquals(RegulatoryPackSeedV1.packs.map { it.marketCode }, packs.map { it.marketCode })
        assertEquals(
            RegulatoryPackSeedV1.packs.map { it.licenceClass },
            packs.map { it.licenceClass },
        )
    }

    @Test
    fun `each v2 digest is PackVersionDigest's over version 1's parameters plus weekend_days`() {
        val mismatches =
            packs.mapNotNull { pack ->
                val computed =
                    PackVersionDigest.of(
                        pack.packCode,
                        RegulatoryPackSeedV2.VERSION_NUMBER,
                        RegulatoryPackSeedV2.EFFECTIVE_FROM,
                        catalogueCheck(pack).requireValid(),
                    )
                if (computed == pack.expectedDigest) {
                    null
                } else {
                    "${pack.packCode} computed digest is $computed"
                }
            }
        assertEquals(emptyList(), mismatches, "expected v2 digests differ from the computed ones")
    }

    @Test
    fun `each v2 passes the catalogue for its licence class`() {
        packs.forEach { pack ->
            assertEquals(
                emptyList(),
                catalogueCheck(pack).violations,
                "${pack.packCode} v2 is refused by the catalogue",
            )
        }
    }

    @Test
    fun `v2 differs from v1 by exactly the weekend_days key, added`() {
        RegulatoryPackSeedV1.packs.zip(packs).forEach { (v1, v2) ->
            val differences =
                RegulatoryParameterDiff.between(
                    catalogueCheck(v1).requireValid(),
                    catalogueCheck(v2).requireValid(),
                )
            assertEquals(
                listOf(RegulatoryPackSeedV2.WEEKEND_KEY),
                differences.map { it.parameterKey },
                "${v1.packCode}: the keys that differ",
            )
            assertEquals(ParameterChangeKind.ADDED, differences.single().kind, v1.packCode)
        }
    }

    @Test
    fun `version 1's parameters are unchanged in version 2, in both values and citations`() {
        RegulatoryPackSeedV1.packs.zip(packs).forEach { (v1, v2) ->
            val kept = v2.parameters.filterNot { it.key == RegulatoryPackSeedV2.WEEKEND_KEY }
            assertEquals(v1.parameters, kept, "${v1.packCode}: version 1's parameters")
        }
    }

    @Test
    fun `the weekend value is canonical, Monday-first, and cited as a decision`() {
        val weekend = RegulatoryPackSeedV2.WEEKEND
        val names = listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY).map { it.name }
        assertEquals(
            "[\"${names[0]}\",\"${names[1]}\"]",
            weekend.canonicalValueJson,
            "the value is Saturday then Sunday",
        )
        assertEquals(
            names,
            CanonicalJson.parseOrNull(weekend.canonicalValueJson)?.map { it.asText() },
        )
        assertEquals(
            DayOfWeek.entries
                .filter {
                    it in
                        setOf(
                            DayOfWeek.SATURDAY,
                            DayOfWeek.SUNDAY,
                        )
                }.map { it.name },
            names,
            "the enum order is Monday first, so the list is already canonical",
        )
        assertEquals("ADR 0060 Q16", weekend.citation)
        val definition = checkNotNull(RegulatoryParameterCatalog.definition(weekend.key))
        assertTrue(
            CitationForm.DECISION in definition.citationForms,
            "weekend_days cites a decision",
        )
    }

    @Test
    fun `every v2 pack seeds the weekend and omits no key that version 1 seeds`() {
        val catalogue = RegulatoryParameterCatalog.keys()
        packs.forEach { pack ->
            val seeded = pack.parameters.map { it.key }
            val omitted = pack.omitted.map { it.key }
            assertEquals(seeded.size, seeded.toSet().size, "${pack.packCode} seeds a key twice")
            assertTrue(
                seeded.toSet().intersect(omitted.toSet()).isEmpty(),
                "${pack.packCode} seeds and omits the same key",
            )
            assertEquals(catalogue, (seeded + omitted).toSet(), "${pack.packCode} key coverage")
            assertTrue(RegulatoryPackSeedV2.WEEKEND_KEY in seeded, pack.packCode)
            assertTrue(RegulatoryPackSeedV2.WEEKEND_KEY !in omitted, pack.packCode)
        }
    }

    @Test
    fun `version 2 starts on 2027-01-01 and version 1 closes the day before`() {
        assertEquals(LocalDate.of(2027, 1, 1), RegulatoryPackSeedV2.EFFECTIVE_FROM)
        assertEquals(
            RegulatoryPackSeedV2.EFFECTIVE_FROM.minusDays(1),
            RegulatoryPackSeedV2.V1_EFFECTIVE_TO,
        )
        assertTrue(
            RegulatoryPackSeedV2.EFFECTIVE_FROM.isAfter(RegulatoryPackSeedV1.EFFECTIVE_FROM),
            "version 2 starts after version 1",
        )
        assertEquals(2, RegulatoryPackSeedV2.VERSION_NUMBER)
    }

    @Test
    fun `every v2 text is ASCII and the change summary fits the 2000-character bound`() {
        assertTrue(RegulatoryPackSeedV2.packs.all { it.changeSummary.length <= SUMMARY_LIMIT })
        packs.forEach { pack ->
            val texts =
                listOf(pack.packCode, pack.changeSummary) +
                    pack.parameters.flatMap { listOf(it.key, it.canonicalValueJson, it.citation) } +
                    pack.omitted.flatMap { listOf(it.key, it.reason) }
            texts.forEach { text ->
                assertTrue(
                    text.all { it.code < ASCII_LIMIT },
                    "${pack.packCode} holds non-ASCII text",
                )
            }
        }
    }

    private fun catalogueCheck(pack: SeedPackV2) =
        checkParameters(pack.licenceClass, pack.parameters)

    private fun catalogueCheck(pack: SeedPack) = checkParameters(pack.licenceClass, pack.parameters)

    private fun checkParameters(
        licenceClass: String,
        parameters: List<SeedParameter>,
    ) = RegulatoryParameterCatalog.checkVersion(
        licenceClass,
        parameters.map {
            ProposedParameter(
                parameterKey = it.key,
                valueType = it.valueType,
                valueJson = it.canonicalValueJson,
                sourceCitation = it.citation,
            )
        },
    )

    private companion object {
        const val ASCII_LIMIT = 128
        const val SUMMARY_LIMIT = 2000
    }
}
