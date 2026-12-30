package com.finaxis.platform.regulatory.seed

import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.time.LocalDate
import java.util.UUID

/**
 * How the ERD classes the evidence for a seeded value (`docs/database/regulatory-erd.md`, "The
 * keys"): a quoted primary clause, a signed-off owner decision, or an identity fact cited to a
 * standard the owner accepted (ERD "Open items", item 1).
 */
internal enum class SeedEvidence {
    /** A figure quoted from a primary text, cited `GN 675 of 2019` or `LN 82 of 2020`. */
    VERIFIED,

    /** A language decision recorded in ADR 0060 W7, cited `ADR 0060 W7`. */
    OWNER_DECISION,

    /**
     * An ISO 4217 or IANA identity fact, verified by the owner's sign-off on 2026-12-23 without
     * the standard being read: ADR 0060 Q15 as amended, ERD "Open items" item 1 (the #511 plan's
     * owner question O1; not #510's O1, the per-instance eviction).
     */
    OWNER_ACCEPTED_STANDARD,
}

/**
 * The ERD status of a key a version leaves out (ADR 0060 Q15). Closed on purpose: a key that is
 * neither a gap nor unverified cannot be omitted.
 */
internal enum class ErdStatus {
    /** No figure or policy exists to seed: the ERD marks the key `GAP`. */
    GAP,

    /** A figure is named in the ERD but not verified against a primary text: `UNVERIFIED`. */
    UNVERIFIED,
}

/** One seeded parameter, exactly as the owner signs it off and V64 writes it. */
internal data class SeedParameter(
    /** The catalogue key. */
    val key: String,
    /** The storage type the catalogue gives the key. */
    val valueType: RegulatoryParameterValueType,
    /** The value in the catalogue's canonical JSON text. */
    val canonicalValueJson: String,
    /** The source citation, exactly as it enters the digest. */
    val citation: String,
    /** The evidence class of the value. */
    val evidence: SeedEvidence,
)

/** A key the version leaves out, with the ERD status and the reason (ADR 0060 Q15). */
internal data class OmittedKey(
    /** The catalogue key left out. */
    val key: String,
    /** The ERD status: [ErdStatus.GAP] or [ErdStatus.UNVERIFIED]. */
    val erdStatus: ErdStatus,
    /** Why the key is not seeded. Never a figure. */
    val reason: String,
)

/** One pack and its version 1. */
internal data class SeedPack(
    /** The pack code, `market-regulator-licence class`. */
    val packCode: String,
    /** The market code. */
    val marketCode: String,
    /** The regulator code. */
    val regulator: String,
    /** The licence class. */
    val licenceClass: String,
    /** The pack's name (ASCII, 1 to 200 characters). */
    val name: String,
    /** The version's effective-from date. */
    val effectiveFrom: LocalDate,
    /** The change summary of the version (not in the digest). */
    val changeSummary: String,
    /** The content digest `PackVersionDigest.of` gives over the parameters. */
    val expectedDigest: String,
    /** The seeded parameters. */
    val parameters: List<SeedParameter>,
    /** The keys the version leaves out. */
    val omitted: List<OmittedKey>,
)

/**
 * The single reviewable source of V64 (#511, decision B): the four packs and their version 1,
 * copied from the ERD's VERIFIED rows, ADR 0060 W7 and the plan's tables. The migration, the
 * integration tests and the ERD's sign-off table are all checked against this object.
 */
internal object RegulatoryPackSeedV1 {
    /** The author sentinel (#511, decision D): `proposed_by`, `submitted_by` and `created_by`. */
    val AUTHOR_SENTINEL: UUID = UUID.fromString("00000000-0000-0000-0511-000000000001")

    /** The approver sentinel (#511, decision D): `approved_by` and the `APPROVE` row's author. */
    val APPROVER_SENTINEL: UUID = UUID.fromString("00000000-0000-0000-0511-000000000002")

    /** The effective-from date of every version 1 (#511, decision F). */
    val EFFECTIVE_FROM: LocalDate = LocalDate.of(2026, 1, 1)

    private const val TANZANIA_SUMMARY =
        "Version 1, seeded by V64 (#511): the values of GN 675 of 2019 (as made, Bank of " +
            "Tanzania copy) marked VERIFIED in docs/database/regulatory-erd.md and the " +
            "languages of ADR 0060 W7, signed off by the owner on the #511 pull request. " +
            "Keys not verified are left out (ADR 0060 Q15) except market_currency and " +
            "market_timezone, which are cited to ISO 4217 and the IANA Time Zone Database, " +
            "not to a regulator, and await owner sign-off (ERD Open items, item 1)."

    private const val KENYA_NWDT_SUMMARY =
        "Version 1, seeded by V64 (#511): the values of LN 82 of 2020 (as made, Kenya " +
            "Gazette Supplement No. 67) marked VERIFIED in docs/database/regulatory-erd.md " +
            "and the languages of ADR 0060 W7, signed off by the owner on the #511 pull " +
            "request. Keys not verified are left out (ADR 0060 Q15) except market_currency " +
            "and market_timezone, which are cited to ISO 4217 and the IANA Time Zone " +
            "Database, not to a regulator, and await owner sign-off (ERD Open items, item " +
            "1)."

    private const val KENYA_DT_SUMMARY =
        "Version 1, seeded by V64 (#511): the languages of ADR 0060 W7 and the market currency " +
            "and time zone only. LN 95 of 2010 could not be read, so no prudential value is " +
            "seeded (ADR 0060 Q15); a later version adds them through the lifecycle."

    /**
     * NWDT: LN 82 is read, and its prescribed forms head their columns with a year-end date. That
     * suggests the financial year but does not state it, so the start stays unverified.
     */
    private const val FINANCIAL_YEAR_NWDT_NOT_STATED =
        "The Kenyan financial-year start is not stated in LN 82; its prescribed forms head " +
            "their columns with a year-end date, which suggests but does not state it"

    /** DT: LN 95 was not read, so nothing in it, the financial year included, is verified. */
    private const val FINANCIAL_YEAR_DT_NOT_READ =
        "Kenyan financial-year rule not read (LN 95 not read)"

    private const val LN_95_NOT_READ = "ERD: UNVERIFIED, LN 95 not read"

    private const val NO_FIGURE_KNOWN = "No figure known"

    private const val NO_FIGURE_READ = "No figure read"

    private val tanzaniaLanguages: List<SeedParameter> =
        listOf(
            SeedParameter(
                key = "supported_languages",
                valueType = RegulatoryParameterValueType.LANGUAGE_LIST,
                canonicalValueJson = "[\"en\",\"sw\"]",
                citation = "ADR 0060 W7",
                evidence = SeedEvidence.OWNER_DECISION,
            ),
            SeedParameter(
                key = "default_language",
                valueType = RegulatoryParameterValueType.LANGUAGE,
                canonicalValueJson = "\"en\"",
                citation = "ADR 0060 W7",
                evidence = SeedEvidence.OWNER_DECISION,
            ),
        )

    /** The Tanzanian ratios and ceilings, which bind every SACCOS whatever its category. */
    private val tanzaniaRatios: List<SeedParameter> =
        listOf(
            SeedParameter(
                key = "min_core_capital_to_total_assets_pct",
                valueType = RegulatoryParameterValueType.PERCENT,
                canonicalValueJson = "\"8\"",
                citation = "GN 675 of 2019, reg 18(3)(a)",
                evidence = SeedEvidence.VERIFIED,
            ),
            SeedParameter(
                key = "min_institutional_capital_to_total_assets_pct",
                valueType = RegulatoryParameterValueType.PERCENT,
                canonicalValueJson = "\"6\"",
                citation = "GN 675 of 2019, reg 18(3)(b)",
                evidence = SeedEvidence.VERIFIED,
            ),
            SeedParameter(
                key = "min_net_institutional_capital_to_total_assets_pct",
                valueType = RegulatoryParameterValueType.PERCENT,
                canonicalValueJson = "\"6\"",
                citation = "GN 675 of 2019, reg 18(3)(c)",
                evidence = SeedEvidence.VERIFIED,
            ),
            SeedParameter(
                key = "min_liquidity_ratio_pct",
                valueType = RegulatoryParameterValueType.PERCENT,
                canonicalValueJson = "\"15\"",
                citation = "GN 675 of 2019, reg 46(1)",
                evidence = SeedEvidence.VERIFIED,
            ),
            SeedParameter(
                key = "max_external_borrowing_to_total_assets_pct",
                valueType = RegulatoryParameterValueType.PERCENT,
                canonicalValueJson = "\"25\"",
                citation = "GN 675 of 2019, reg 48(1)(b)",
                evidence = SeedEvidence.VERIFIED,
            ),
        )

    /** The seeded parameters of the two Tanzanian packs, with the category's own minimum. */
    private fun tanzaniaParameters(minCoreCapital: SeedParameter): List<SeedParameter> =
        tanzaniaLanguages +
            listOf(
                SeedParameter(
                    key = "market_currency",
                    valueType = RegulatoryParameterValueType.CURRENCY,
                    canonicalValueJson = "\"TZS\"",
                    citation = "ISO 4217",
                    evidence = SeedEvidence.OWNER_ACCEPTED_STANDARD,
                ),
                SeedParameter(
                    key = "market_timezone",
                    valueType = RegulatoryParameterValueType.TIMEZONE,
                    canonicalValueJson = "\"Africa/Dar_es_Salaam\"",
                    citation = "IANA Time Zone Database",
                    evidence = SeedEvidence.OWNER_ACCEPTED_STANDARD,
                ),
                SeedParameter(
                    key = "financial_year_start",
                    valueType = RegulatoryParameterValueType.MONTH_DAY,
                    canonicalValueJson = "\"01-01\"",
                    citation = "GN 675 of 2019, reg 51(3)",
                    evidence = SeedEvidence.VERIFIED,
                ),
                minCoreCapital,
            ) + tanzaniaRatios

    /** The keys every pack leaves out: the policy and identity GAPs of Q15, and a later key. */
    private val omittedEverywhere: List<OmittedKey> =
        listOf(
            OmittedKey(
                key = "member_identity_document",
                erdStatus = ErdStatus.GAP,
                reason =
                    "No identity instrument read; enum members are a placeholder (ERD open " +
                        "item 2)",
            ),
            OmittedKey(
                key = "authority_limits_required",
                erdStatus = ErdStatus.GAP,
                reason = "The SASRA appendix that motivates it was not read (D10)",
            ),
            OmittedKey(
                key = "business_day_convention",
                erdStatus = ErdStatus.GAP,
                reason = "Policy choice the owner has not made (Q3)",
            ),
            OmittedKey(
                key = "weekend_days",
                erdStatus = ErdStatus.GAP,
                reason = "Policy choice the owner has not made (ERD open item 5)",
            ),
            OmittedKey(
                key = "required_classification_schemes",
                erdStatus = ErdStatus.GAP,
                reason = "No scheme has reporting lines yet",
            ),
            OmittedKey(
                key = "reserve_transfer_min_of_surplus",
                erdStatus = ErdStatus.UNVERIFIED,
                reason = "The instrument's text is not verified",
            ),
            OmittedKey(
                key = "identity_verification_source",
                erdStatus = ErdStatus.GAP,
                reason = "The owner has not confirmed the value",
            ),
            OmittedKey(
                key = "member_tax_identifier_required",
                erdStatus = ErdStatus.GAP,
                reason = "No pack version publishes it yet",
            ),
            OmittedKey(
                key = "individual_required_documents",
                erdStatus = ErdStatus.GAP,
                reason = "No pack version publishes it yet",
            ),
            OmittedKey(
                key = "entity_required_documents",
                erdStatus = ErdStatus.GAP,
                reason = "A later version adds it for Kenya",
            ),
            OmittedKey(
                key = "entity_required_identifiers",
                erdStatus = ErdStatus.GAP,
                reason = "No pack version publishes it yet",
            ),
            OmittedKey(
                key = "kyc_refresh_months",
                erdStatus = ErdStatus.GAP,
                reason = "No value is sourced",
            ),
            OmittedKey(
                key = "data_subject_response_days",
                erdStatus = ErdStatus.GAP,
                reason = "No value is sourced",
            ),
            OmittedKey(
                key = "max_exit_notice_days",
                erdStatus = ErdStatus.GAP,
                reason = "A later version adds it for Kenya",
            ),
            OmittedKey(
                key = "min_dormancy_months",
                erdStatus = ErdStatus.GAP,
                reason = "A later version adds it for Kenya",
            ),
            OmittedKey(
                key = "share_refund_allowed",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "compulsory_shares_seizable",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "share_terms_increase_requires_approval",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "max_share_ownership_percent",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "share_transfer_allowed",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "share_transfer_min_holding_months",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "share_offset_notice_days",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "dividend_allowed_bases",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "share_buildup_initial_percent",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "share_buildup_months",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "dividend_requires_regulator_approval",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "dividend_withholding_tax_percent",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "reconciliation_resolve_days",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "reconciliation_escalate_days",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "deposit_product_types_allowed",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "member_to_member_transfer_allowed",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "interest_withholding_tax_percent",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "savings_dormancy_months",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "unclaimed_after_months",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "unclaimed_after_months_renewing_term",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "unclaimed_destination",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "unclaimed_notice_days",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "unclaimed_needs_general_meeting",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "deposit_refund_max_days",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "deposit_offset_notice_days",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
            OmittedKey(
                key = "loan_committee_required",
                erdStatus = ErdStatus.GAP,
                reason = "Not published yet",
            ),
        )

    private val tanzaniaOmitted: List<OmittedKey> =
        omittedEverywhere +
            listOf(
                OmittedKey(
                    key = "min_core_capital_to_deposits_pct",
                    erdStatus = ErdStatus.GAP,
                    reason = "reg 18 read: no such ratio",
                ),
                OmittedKey(
                    key = "min_retained_and_reserves_share_of_core_capital_pct",
                    erdStatus = ErdStatus.GAP,
                    reason = NO_FIGURE_READ,
                ),
            )

    private val tierAMinimumCapital =
        SeedParameter(
            key = "min_core_capital_amount",
            valueType = RegulatoryParameterValueType.MONEY,
            canonicalValueJson = "{\"amount\":\"10000000\",\"currency\":\"TZS\"}",
            citation = "GN 675 of 2019, reg 18(1)",
            evidence = SeedEvidence.VERIFIED,
        )

    private val tierBMinimumCapital =
        SeedParameter(
            key = "min_core_capital_amount",
            valueType = RegulatoryParameterValueType.MONEY,
            canonicalValueJson = "{\"amount\":\"200000000\",\"currency\":\"TZS\"}",
            citation = "GN 675 of 2019, reg 18(2)",
            evidence = SeedEvidence.VERIFIED,
        )

    private val kenyaDtOmitted: List<OmittedKey> =
        omittedEverywhere +
            listOf(
                OmittedKey(
                    "financial_year_start",
                    ErdStatus.UNVERIFIED,
                    FINANCIAL_YEAR_DT_NOT_READ,
                ),
                OmittedKey("min_core_capital_amount", ErdStatus.UNVERIFIED, LN_95_NOT_READ),
                OmittedKey(
                    "min_core_capital_to_total_assets_pct",
                    ErdStatus.UNVERIFIED,
                    LN_95_NOT_READ,
                ),
                OmittedKey(
                    "min_institutional_capital_to_total_assets_pct",
                    ErdStatus.UNVERIFIED,
                    LN_95_NOT_READ,
                ),
                OmittedKey(
                    "min_net_institutional_capital_to_total_assets_pct",
                    ErdStatus.GAP,
                    NO_FIGURE_KNOWN,
                ),
                OmittedKey(
                    "min_core_capital_to_deposits_pct",
                    ErdStatus.UNVERIFIED,
                    LN_95_NOT_READ,
                ),
                OmittedKey(
                    "min_retained_and_reserves_share_of_core_capital_pct",
                    ErdStatus.GAP,
                    NO_FIGURE_KNOWN,
                ),
                OmittedKey("min_liquidity_ratio_pct", ErdStatus.UNVERIFIED, LN_95_NOT_READ),
                OmittedKey(
                    "max_external_borrowing_to_total_assets_pct",
                    ErdStatus.UNVERIFIED,
                    LN_95_NOT_READ,
                ),
            )

    private val kenyaNwdtOmitted: List<OmittedKey> =
        omittedEverywhere +
            listOf(
                OmittedKey(
                    "financial_year_start",
                    ErdStatus.UNVERIFIED,
                    FINANCIAL_YEAR_NWDT_NOT_STATED,
                ),
                OmittedKey(
                    "min_institutional_capital_to_total_assets_pct",
                    ErdStatus.GAP,
                    "reg 11 read: no such ratio",
                ),
                OmittedKey(
                    "min_net_institutional_capital_to_total_assets_pct",
                    ErdStatus.GAP,
                    NO_FIGURE_READ,
                ),
            )

    /**
     * The four packs in the order of the plan: `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT`,
     * `KE-SASRA-NWDT`.
     */
    val packs: List<SeedPack> =
        listOf(
            SeedPack(
                packCode = "TZ-TCDC-TIER3A",
                marketCode = "TZ",
                regulator = "TCDC",
                licenceClass = RegulatoryLicenceClasses.TIER3A,
                name = "Tanzania Tier 3 SACCOS, category A licence (GN 675 of 2019)",
                effectiveFrom = EFFECTIVE_FROM,
                changeSummary = TANZANIA_SUMMARY,
                expectedDigest = "8a5592566da35cc6d0454cc10c408307b8bbea36d31a3276e148fd25649c675e",
                parameters = tanzaniaParameters(tierAMinimumCapital),
                omitted = tanzaniaOmitted,
            ),
            SeedPack(
                packCode = "TZ-TCDC-TIER3B",
                marketCode = "TZ",
                regulator = "TCDC",
                licenceClass = RegulatoryLicenceClasses.TIER3B,
                name = "Tanzania Tier 3 SACCOS, category B licence (GN 675 of 2019)",
                effectiveFrom = EFFECTIVE_FROM,
                changeSummary = TANZANIA_SUMMARY,
                expectedDigest = "eb862d344772cc226500794a2119db8200ea4f54ccf4a4c90ec9b5a046fd4091",
                parameters = tanzaniaParameters(tierBMinimumCapital),
                omitted = tanzaniaOmitted,
            ),
            SeedPack(
                packCode = "KE-SASRA-DT",
                marketCode = "KE",
                regulator = "SASRA",
                licenceClass = RegulatoryLicenceClasses.DT,
                name = "Kenya deposit-taking Sacco societies (LN 95 of 2010)",
                effectiveFrom = EFFECTIVE_FROM,
                changeSummary = KENYA_DT_SUMMARY,
                expectedDigest = "b0b4a47fd4aac97de8f8d227eb9f80e4a9e5bb82a965213c123f83976aa47e50",
                parameters =
                    listOf(
                        SeedParameter(
                            key = "supported_languages",
                            valueType = RegulatoryParameterValueType.LANGUAGE_LIST,
                            canonicalValueJson = "[\"en\"]",
                            citation = "ADR 0060 W7",
                            evidence = SeedEvidence.OWNER_DECISION,
                        ),
                        SeedParameter(
                            key = "default_language",
                            valueType = RegulatoryParameterValueType.LANGUAGE,
                            canonicalValueJson = "\"en\"",
                            citation = "ADR 0060 W7",
                            evidence = SeedEvidence.OWNER_DECISION,
                        ),
                        SeedParameter(
                            key = "market_currency",
                            valueType = RegulatoryParameterValueType.CURRENCY,
                            canonicalValueJson = "\"KES\"",
                            citation = "ISO 4217",
                            evidence = SeedEvidence.OWNER_ACCEPTED_STANDARD,
                        ),
                        SeedParameter(
                            key = "market_timezone",
                            valueType = RegulatoryParameterValueType.TIMEZONE,
                            canonicalValueJson = "\"Africa/Nairobi\"",
                            citation = "IANA Time Zone Database",
                            evidence = SeedEvidence.OWNER_ACCEPTED_STANDARD,
                        ),
                    ),
                omitted = kenyaDtOmitted,
            ),
            SeedPack(
                packCode = "KE-SASRA-NWDT",
                marketCode = "KE",
                regulator = "SASRA",
                licenceClass = RegulatoryLicenceClasses.NWDT,
                name = "Kenya specified non-deposit-taking Sacco societies (LN 82 of 2020)",
                effectiveFrom = EFFECTIVE_FROM,
                changeSummary = KENYA_NWDT_SUMMARY,
                expectedDigest = "604f7e11329fc08c0518da96303a5a981e8423db7e685ac2cd0c372c1142d1f5",
                parameters =
                    listOf(
                        SeedParameter(
                            key = "supported_languages",
                            valueType = RegulatoryParameterValueType.LANGUAGE_LIST,
                            canonicalValueJson = "[\"en\"]",
                            citation = "ADR 0060 W7",
                            evidence = SeedEvidence.OWNER_DECISION,
                        ),
                        SeedParameter(
                            key = "default_language",
                            valueType = RegulatoryParameterValueType.LANGUAGE,
                            canonicalValueJson = "\"en\"",
                            citation = "ADR 0060 W7",
                            evidence = SeedEvidence.OWNER_DECISION,
                        ),
                        SeedParameter(
                            key = "market_currency",
                            valueType = RegulatoryParameterValueType.CURRENCY,
                            canonicalValueJson = "\"KES\"",
                            citation = "ISO 4217",
                            evidence = SeedEvidence.OWNER_ACCEPTED_STANDARD,
                        ),
                        SeedParameter(
                            key = "market_timezone",
                            valueType = RegulatoryParameterValueType.TIMEZONE,
                            canonicalValueJson = "\"Africa/Nairobi\"",
                            citation = "IANA Time Zone Database",
                            evidence = SeedEvidence.OWNER_ACCEPTED_STANDARD,
                        ),
                        SeedParameter(
                            key = "min_core_capital_amount",
                            valueType = RegulatoryParameterValueType.MONEY,
                            canonicalValueJson = "{\"amount\":\"5000000\",\"currency\":\"KES\"}",
                            citation = "LN 82 of 2020, reg 11(1)(a)",
                            evidence = SeedEvidence.VERIFIED,
                        ),
                        SeedParameter(
                            key = "min_core_capital_to_total_assets_pct",
                            valueType = RegulatoryParameterValueType.PERCENT,
                            canonicalValueJson = "\"8\"",
                            citation = "LN 82 of 2020, reg 11(1)(b)",
                            evidence = SeedEvidence.VERIFIED,
                        ),
                        SeedParameter(
                            key = "min_core_capital_to_deposits_pct",
                            valueType = RegulatoryParameterValueType.PERCENT,
                            canonicalValueJson = "\"5\"",
                            citation = "LN 82 of 2020, reg 11(1)(c)",
                            evidence = SeedEvidence.VERIFIED,
                        ),
                        SeedParameter(
                            key = "min_retained_and_reserves_share_of_core_capital_pct",
                            valueType = RegulatoryParameterValueType.PERCENT,
                            canonicalValueJson = "\"50\"",
                            citation = "LN 82 of 2020, reg 11(1)(b) proviso",
                            evidence = SeedEvidence.VERIFIED,
                        ),
                        SeedParameter(
                            key = "min_liquidity_ratio_pct",
                            valueType = RegulatoryParameterValueType.PERCENT,
                            canonicalValueJson = "\"10\"",
                            citation = "LN 82 of 2020, reg 14(3)",
                            evidence = SeedEvidence.VERIFIED,
                        ),
                        SeedParameter(
                            key = "max_external_borrowing_to_total_assets_pct",
                            valueType = RegulatoryParameterValueType.PERCENT,
                            canonicalValueJson = "\"25\"",
                            citation = "LN 82 of 2020, reg 35(1)",
                            evidence = SeedEvidence.VERIFIED,
                        ),
                    ),
                omitted = kenyaNwdtOmitted,
            ),
        )

    /**
     * The proposal the catalogue judges for [pack]: its parameters as the owner signed them,
     * declaring each catalogue type.
     */
    fun proposed(pack: SeedPack): List<ProposedParameter> =
        pack.parameters.map {
            ProposedParameter(
                parameterKey = it.key,
                valueType = it.valueType,
                valueJson = it.canonicalValueJson,
                sourceCitation = it.citation,
            )
        }
}
