package com.finaxis.platform.regulatory.seed

import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.time.LocalDate

/** One pack and its version 2, as `V66` seeds it (readiness follow-up 3, ADR 0060 Q16). */
internal data class SeedPackV2(
    /** The pack code, the same as version 1's. */
    val packCode: String,
    /** The market code. */
    val marketCode: String,
    /** The licence class. */
    val licenceClass: String,
    /** The change summary of the version (not in the digest). */
    val changeSummary: String,
    /** The content digest `PackVersionDigest.of` gives over the parameters. */
    val expectedDigest: String,
    /** The seeded parameters: version 1's, plus `weekend_days`. */
    val parameters: List<SeedParameter>,
    /** The keys the version leaves out: version 1's, less `weekend_days`. */
    val omitted: List<OmittedKey>,
)

/**
 * The single reviewable source of `V66` (readiness follow-up 3): version 2 of each of the four
 * packs of [RegulatoryPackSeedV1]. Version 2 is version 1's parameters unchanged plus the one key
 * `weekend_days`, Saturday and Sunday, cited `ADR 0060 Q16` (an owner policy choice, not a legal
 * source). It takes effect on [EFFECTIVE_FROM], and version 1 is superseded the day before. The
 * migration's preconditions read version 1 as `V64` left it, and its post-conditions are the
 * digests and rows of this object.
 */
internal object RegulatoryPackSeedV2 {
    /** The first day version 2 governs (`V66`, ADR 0060 Q16). */
    val EFFECTIVE_FROM: LocalDate = LocalDate.of(2027, 1, 1)

    /** The last day version 1 governs: the day before [EFFECTIVE_FROM]. */
    val V1_EFFECTIVE_TO: LocalDate = EFFECTIVE_FROM.minusDays(1)

    /** The version number of every version 2. */
    const val VERSION_NUMBER = 2

    /** The citation of `weekend_days`: a decision, which the catalogue's CitationRule admits. */
    const val WEEKEND_CITATION = "ADR 0060 Q16"

    /** The key version 2 adds. */
    const val WEEKEND_KEY = "weekend_days"

    /** The weekend value: Saturday and Sunday, in Monday-first order. */
    val WEEKEND: SeedParameter =
        SeedParameter(
            key = WEEKEND_KEY,
            valueType = RegulatoryParameterValueType.ENUM,
            canonicalValueJson = "[\"SATURDAY\",\"SUNDAY\"]",
            citation = WEEKEND_CITATION,
            evidence = SeedEvidence.OWNER_DECISION,
        )

    private const val CHANGE_SUMMARY =
        "Version 2, seeded by V66 (readiness follow-up 3): version 1's parameters unchanged, " +
            "plus weekend_days SATURDAY and SUNDAY, the owner's policy choice recorded as ADR " +
            "0060 Q16 (not a legal source). Version 1 is superseded on 31-12-2026."

    /**
     * The four packs of version 2, in the order of [RegulatoryPackSeedV1.packs]. Each digest is
     * the one `PackVersionDigest.of` gives for the pack's parameters at version 2 (the definition
     * test computes and checks it).
     */
    val packs: List<SeedPackV2> =
        listOf(
            v2Of(
                "TZ-TCDC-TIER3A",
                "dcfa213f0a34562a66373d37f673239c257a3be3941002628fdf3dea032cf573",
            ),
            v2Of(
                "TZ-TCDC-TIER3B",
                "5dea90457f6b0a6d6d7b2e4a605482c0e0212fad674aca00fbc74c73bb347448",
            ),
            v2Of(
                "KE-SASRA-DT",
                "9a28396f9a439fcbf53eca5a824ecc108abb1e2688d67c36f2f61c2b3b20ba4d",
            ),
            v2Of(
                "KE-SASRA-NWDT",
                "a67f2d0cdb3a88cd38886a6f9017cdb85dfc903a93b7005d5137cbaadaeb3636",
            ),
        )

    /** Version 1 of [packCode], with `weekend_days` added and the digest [expectedDigest]. */
    private fun v2Of(
        packCode: String,
        expectedDigest: String,
    ): SeedPackV2 {
        val v1 = RegulatoryPackSeedV1.packs.single { it.packCode == packCode }
        return SeedPackV2(
            packCode = v1.packCode,
            marketCode = v1.marketCode,
            licenceClass = v1.licenceClass,
            changeSummary = CHANGE_SUMMARY,
            expectedDigest = expectedDigest,
            parameters = v1.parameters + WEEKEND,
            omitted = v1.omitted.filterNot { it.key == WEEKEND_KEY },
        )
    }
}
