package com.finaxis.platform.regulatory.seed

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The seed definition on its own (#511, Task 1): the catalogue accepts every pack, the digests are
 * the ones `PackVersionDigest` gives, every seeded value is verified or an owner decision, and the
 * omitted keys are the rest of the catalogue. No Spring context and no database.
 */
class RegulatoryPackSeedDefinitionTests {
    private val packs = RegulatoryPackSeedV1.packs

    private val verifiedCitation =
        Regex("""^(GN 675 of 2019|LN 82 of 2020), reg [0-9]+(\([0-9a-z]+\))*( proviso)?$""")

    /**
     * The one primary instrument each pack's VERIFIED values cite (ERD "Sources"). A pack absent
     * from this map has no VERIFIED value: `KE-SASRA-DT`, whose LN 95 was not read (#511 O3).
     */
    private val verifiedInstruments =
        mapOf(
            "TZ-TCDC-TIER3A" to "GN 675 of 2019",
            "TZ-TCDC-TIER3B" to "GN 675 of 2019",
            "KE-SASRA-NWDT" to "LN 82 of 2020",
        )

    /**
     * The references a reason may carry without stating a figure: an instrument number (`LN 95`,
     * `GN 675`), a year from 1900 to 2099 after `of`, a regulation with its sub-paragraphs
     * (`reg 11(1)(a)`), an ERD open item (`item 2`), and an ADR decision label (`Q3`, `D10`).
     * Nothing else is exempt, so a remaining digit is a figure (an amount, a percentage or a
     * count).
     */
    private val reasonReference =
        Regex(
            """\b(LN|GN) \d+\b|\bof (19|20)\d{2}\b""" +
                """|\breg \d+(\([0-9a-z]+\))*|\bitem \d+\b|\b[QD]\d+\b""",
        )

    private val ownerAcceptedIdentityKeys =
        setOf(
            RegulatoryParameterCatalog.MARKET_CURRENCY,
            RegulatoryParameterCatalog.MARKET_TIMEZONE,
        )

    private val languageKeys =
        setOf(
            RegulatoryParameterCatalog.SUPPORTED_LANGUAGES,
            RegulatoryParameterCatalog.DEFAULT_LANGUAGE,
        )

    @Test
    fun `there are exactly the four packs of ADR 0060 D2 as amended by Q10`() {
        assertEquals(
            listOf("TZ-TCDC-TIER3A", "TZ-TCDC-TIER3B", "KE-SASRA-DT", "KE-SASRA-NWDT"),
            packs.map { it.packCode },
        )
        packs.forEach { pack ->
            assertEquals(
                "${pack.marketCode}-${pack.regulator}-${pack.licenceClass}",
                pack.packCode,
                "pack code of ${pack.packCode}",
            )
        }
        assertEquals(RegulatoryLicenceClasses.ALL, packs.map { it.licenceClass }.toSet())
    }

    @Test
    fun `every pack passes the catalogue for its licence class`() {
        packs.forEach { pack ->
            assertEquals(
                emptyList(),
                catalogueCheck(pack).violations,
                "${pack.packCode} is refused by the catalogue",
            )
        }
    }

    @Test
    fun `every value is already in the catalogue's canonical form, with its type and citation`() {
        packs.forEach { pack ->
            val accepted = catalogueCheck(pack).parameters.associateBy { it.parameterKey }
            pack.parameters.forEach { parameter ->
                val where = "${pack.packCode} ${parameter.key}"
                val got = accepted[parameter.key]
                assertEquals(
                    parameter.canonicalValueJson,
                    got?.canonicalValueJson,
                    "$where is not in canonical form",
                )
                assertEquals(parameter.valueType, got?.valueType, "$where: value type")
                assertEquals(parameter.citation, got?.sourceCitation, "$where: citation")
            }
        }
    }

    @Test
    fun `each pack's expected digest is PackVersionDigest's`() {
        val mismatches =
            packs.mapNotNull { pack ->
                val computed =
                    PackVersionDigest.of(
                        pack.packCode,
                        1,
                        pack.effectiveFrom,
                        catalogueCheck(pack).requireValid(),
                    )
                if (computed == pack.expectedDigest) {
                    null
                } else {
                    "${pack.packCode} computed digest is $computed"
                }
            }
        assertEquals(emptyList(), mismatches, "expected digests differ from the computed ones")
    }

    @Test
    fun `every seeded value is verified or an owner decision, or an owner-accepted standard`() {
        packs.forEach { pack ->
            pack.parameters.forEach { parameter ->
                val where = "${pack.packCode} ${parameter.key}"
                when (parameter.evidence) {
                    SeedEvidence.OWNER_ACCEPTED_STANDARD -> {
                        assertTrue(parameter.key in ownerAcceptedIdentityKeys, where)
                    }

                    SeedEvidence.OWNER_DECISION -> {
                        assertTrue(parameter.key in languageKeys, where)
                        assertEquals("ADR 0060 W7", parameter.citation, where)
                    }

                    SeedEvidence.VERIFIED -> {
                        assertTrue(verifiedCitation.matches(parameter.citation), where)
                    }
                }
                if (parameter.key in languageKeys) {
                    assertEquals(SeedEvidence.OWNER_DECISION, parameter.evidence, where)
                }
            }
        }
    }

    @Test
    fun `each VERIFIED citation names the pack's own instrument, and DT has no VERIFIED value`() {
        packs.forEach { pack ->
            val instrument = verifiedInstruments[pack.packCode]
            val verified = pack.parameters.filter { it.evidence == SeedEvidence.VERIFIED }
            if (instrument == null) {
                assertEquals(
                    emptyList(),
                    verified.map { it.key },
                    "${pack.packCode} has no primary instrument read, so no VERIFIED value",
                )
            }
            verified.forEach { parameter ->
                assertTrue(
                    parameter.citation.startsWith("$instrument, reg "),
                    "${pack.packCode} ${parameter.key} must cite $instrument",
                )
            }
        }
    }

    @Test
    fun `no omitted reason states a figure, exempting only the references it names`() {
        packs.forEach { pack ->
            pack.omitted.forEach { omitted ->
                assertFalse(
                    statesFigure(omitted.reason),
                    "${pack.packCode} ${omitted.key}: the reason states a figure",
                )
            }
        }
    }

    @Test
    fun `the figure check exempts a year only after of, not any number after of`() {
        assertTrue(statesFigure("a minimum of 5000"), "a count after of is a figure")
        assertTrue(statesFigure("a ratio of 1234"), "a four-digit figure after of is a figure")
        assertFalse(statesFigure("LN 82 of 2020, reg 11(1)(a)"), "a gazetted year is a reference")
        assertFalse(statesFigure("the Act of 2008"), "a year after of is a reference")
    }

    @Test
    fun `seeded and omitted keys of each pack are disjoint and cover the whole catalogue`() {
        val catalogue = RegulatoryParameterCatalog.keys()
        packs.forEach { pack ->
            val seeded = pack.parameters.map { it.key }
            val omitted = pack.omitted.map { it.key }
            assertEquals(seeded.size, seeded.toSet().size, "${pack.packCode} seeds a key twice")
            assertEquals(omitted.size, omitted.toSet().size, "${pack.packCode} omits a key twice")
            assertTrue(
                seeded.toSet().intersect(omitted.toSet()).isEmpty(),
                "${pack.packCode} seeds and omits the same key",
            )
            assertEquals(catalogue, (seeded + omitted).toSet(), "${pack.packCode} key coverage")
            assertEquals(catalogue.size, seeded.size + omitted.size, pack.packCode)
        }
    }

    @Test
    fun `the DT pack seeds no key beyond the languages, currency and time zone`() {
        val dt = packs.single { it.licenceClass == RegulatoryLicenceClasses.DT }
        assertEquals(
            languageKeys + ownerAcceptedIdentityKeys,
            dt.parameters.map { it.key }.toSet(),
        )
    }

    @Test
    fun `the two Tanzanian packs differ only in min_core_capital_amount`() {
        val tier3a = packs.single { it.licenceClass == RegulatoryLicenceClasses.TIER3A }
        val tier3b = packs.single { it.licenceClass == RegulatoryLicenceClasses.TIER3B }
        assertEquals(tier3a.marketCode, tier3b.marketCode)
        assertEquals(tier3a.regulator, tier3b.regulator)
        assertEquals(tier3a.effectiveFrom, tier3b.effectiveFrom)
        assertEquals(tier3a.changeSummary, tier3b.changeSummary)
        assertEquals(tier3a.omitted, tier3b.omitted)
        assertEquals(tier3a.parameters.map { it.key }, tier3b.parameters.map { it.key })
        tier3a.parameters.zip(tier3b.parameters).forEach { (a, b) ->
            if (a.key == RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT) {
                assertNotEquals(a, b, "min_core_capital_amount must differ between A and B")
            } else {
                assertEquals(a, b, "${a.key} must be the same in A and B")
            }
        }
    }

    @Test
    fun `every MONEY value is in the pack's market currency`() {
        packs.forEach { pack ->
            val currency =
                CanonicalJson
                    .parseOrNull(
                        pack.parameters
                            .single {
                                it.key == RegulatoryParameterCatalog.MARKET_CURRENCY
                            }.canonicalValueJson,
                    )?.asText()
            val money =
                pack.parameters.filter {
                    it.valueType == RegulatoryParameterValueType.MONEY
                }
            money.forEach { parameter ->
                val node = CanonicalJson.parseOrNull(parameter.canonicalValueJson)
                assertEquals(currency, node?.get("currency")?.asText(), "${pack.packCode}")
            }
        }
    }

    @Test
    fun `every seeded text is ASCII`() {
        packs.forEach { pack ->
            val texts =
                listOf(pack.packCode, pack.name, pack.changeSummary) +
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

    @Test
    fun `the two sentinels are distinct, are not SystemActor's and are not nil`() {
        val author = RegulatoryPackSeedV1.AUTHOR_SENTINEL
        val approver = RegulatoryPackSeedV1.APPROVER_SENTINEL
        assertNotEquals(author, approver)
        assertNotEquals(SystemActor.ID, author)
        assertNotEquals(SystemActor.ID, approver)
        assertNotEquals(NIL, author)
        assertNotEquals(NIL, approver)
    }

    private fun catalogueCheck(pack: SeedPack) =
        RegulatoryParameterCatalog.checkVersion(
            pack.licenceClass,
            RegulatoryPackSeedV1.proposed(pack),
        )

    /** Whether [reason] states a figure once the references it names are set aside. */
    private fun statesFigure(reason: String): Boolean =
        DIGIT.containsMatchIn(reason.replace(reasonReference, " "))

    private companion object {
        const val ASCII_LIMIT = 128
        val DIGIT = Regex("""\d""")
        val NIL: UUID = UUID(0L, 0L)
    }
}
