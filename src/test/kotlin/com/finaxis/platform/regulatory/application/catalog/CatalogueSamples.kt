package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses

/**
 * One key's samples for the catalogue tests (#506): a citation its form accepts and JSON values
 * the key accepts and refuses. Every key of the catalogue has one.
 */
data class KeySample(
    val key: String,
    val citation: String,
    val accepted: List<String>,
    val refused: List<String>,
)

/** The shared samples of the catalogue tests; [validVersion] is reused by the set-level tests. */
object CatalogueSamples {
    private const val INSTRUMENT_TZ = "GN 675 of 2019, reg 46(1)"
    private const val INSTRUMENT_NWDT = "LN 82 of 2020, reg 14(3)"
    private const val INSTRUMENT_UNCLAIMED = "GN 496 of 2014, reg 62(3)"
    private const val DECISION = "ADR 0060 W7"
    private const val SCHEMES_DECISION = "ADR 0061 A5"
    private const val OWNER_DECISION = "owner decision 17-12-2026"
    private const val MORE_THAN_TEN_LANGUAGES =
        """["en","sw","fr","de","es","it","pt","nl","ar","zh","ja"]"""
    private const val TEN_LANGUAGES = """["en","sw","fr","de","es","it","pt","nl","ar","zh"]"""
    private const val SIX_DAYS =
        """["MONDAY","TUESDAY","WEDNESDAY","THURSDAY","FRIDAY","SATURDAY"]"""
    private const val SEVEN_DAYS =
        """["MONDAY","TUESDAY","WEDNESDAY","THURSDAY","FRIDAY","SATURDAY","SUNDAY"]"""

    /** A ratio key's samples: the percentage range, its boundaries and the usual refusals. */
    private fun percent(
        key: String,
        citation: String = INSTRUMENT_TZ,
        sample: String = "15",
    ) = KeySample(
        key = key,
        citation = citation,
        accepted = listOf("\"$sample\"", "\"0\"", "\"100\"", "\"8.0001\""),
        refused = listOf(sample, "\"100.0001\"", "\"-0.0001\"", "\"8.00001\"", "\"abc\""),
    )

    /** A yes-or-no key's samples. */
    private fun flag(
        key: String,
        citation: String,
    ) = KeySample(
        key = key,
        citation = citation,
        accepted = listOf("true", "false"),
        refused = listOf("\"true\"", "1", "null"),
    )

    /** The rules on dormant and unclaimed savings (#599), cited as `V135` cites them. */
    private fun unclaimedSavings(): List<KeySample> =
        listOf(
            RegulatoryParameterCatalog.SAVINGS_DORMANCY_MONTHS to 1200,
            RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS to 1200,
            RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS_RENEWING_TERM to 1200,
            RegulatoryParameterCatalog.UNCLAIMED_NOTICE_DAYS to 3650,
        ).map { (key, most) ->
            KeySample(
                key,
                INSTRUMENT_UNCLAIMED,
                accepted = listOf("60", "1", "$most"),
                refused = listOf("0", "${most + 1}", "\"60\"", "1.5"),
            )
        } +
            KeySample(
                RegulatoryParameterCatalog.UNCLAIMED_DESTINATION,
                INSTRUMENT_UNCLAIMED,
                accepted = listOf("\"AUTHORITY\"", "\"SOCIETY_RESERVE\""),
                refused = listOf("\"BANK\"", """["AUTHORITY"]""", "1"),
            ) +
            flag(
                RegulatoryParameterCatalog.UNCLAIMED_NEEDS_GENERAL_MEETING,
                INSTRUMENT_UNCLAIMED,
            )

    /** One sample per catalogue key, in the order of the ERD's table. */
    val samples: List<KeySample> =
        listOf(
            KeySample(
                RegulatoryParameterCatalog.SUPPORTED_LANGUAGES,
                DECISION,
                accepted = listOf("""["en","sw"]""", """["en"]""", TEN_LANGUAGES),
                refused =
                    listOf(
                        "[]",
                        "\"en\"",
                        """["en","EN"]""",
                        """["en","en"]""",
                        MORE_THAN_TEN_LANGUAGES,
                    ),
            ),
            KeySample(
                RegulatoryParameterCatalog.DEFAULT_LANGUAGE,
                DECISION,
                accepted = listOf("\"en\"", "\"sw\""),
                refused = listOf("\"EN\"", "\"eng\"", "[\"en\"]", "\"xx\""),
            ),
            KeySample(
                RegulatoryParameterCatalog.MARKET_CURRENCY,
                "ISO 4217",
                accepted = listOf("\"TZS\"", "\"KES\""),
                refused = listOf("\"tzs\"", "\"XXX\"", "\"TZ\"", "840"),
            ),
            KeySample(
                RegulatoryParameterCatalog.MARKET_TIMEZONE,
                "IANA time zone database",
                accepted = listOf("\"Africa/Dar_es_Salaam\"", "\"Africa/Nairobi\""),
                refused = listOf("\"+03:00\"", "\"Mars/Base\"", "\"africa/nairobi\""),
            ),
            KeySample(
                RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT,
                OWNER_DECISION,
                accepted =
                    listOf("""["NATIONAL_ID"]""", """["NATIONAL_ID","PASSPORT"]"""),
                refused = listOf("""["DRIVING_LICENCE"]""", "\"PASSPORT\"", "[]"),
            ),
            KeySample(
                RegulatoryParameterCatalog.FINANCIAL_YEAR_START,
                "GN 675 of 2019, reg 51(3)",
                accepted = listOf("\"01-01\"", "\"28-02\"", "\"31-12\""),
                refused = listOf("\"29-02\"", "\"31-04\"", "\"01-13\"", "\"1-1\"", "\"00-01\""),
            ),
            KeySample(
                RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT,
                "GN 675 of 2019, reg 18(1)",
                accepted = listOf("""{"amount":"10000000","currency":"TZS"}"""),
                refused =
                    listOf(
                        "\"10000000\"",
                        """{"amount":"-1","currency":"TZS"}""",
                        """{"amount":"0","currency":"TZS"}""",
                        """{"amount":"10000000.123","currency":"TZS"}""",
                        """{"amount":"10000000","currency":"XXX"}""",
                        """{"amount":10000000,"currency":"TZS"}""",
                    ),
            ),
            percent(RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT, sample = "8"),
            percent(
                RegulatoryParameterCatalog.MIN_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT,
                sample = "6",
            ),
            percent(
                RegulatoryParameterCatalog.MIN_NET_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT,
                sample = "7",
            ),
            percent(
                RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_DEPOSITS_PCT,
                citation = INSTRUMENT_NWDT,
                sample = "5",
            ),
            percent(
                RegulatoryParameterCatalog.MIN_RETAINED_AND_RESERVES_SHARE_OF_CORE_CAPITAL_PCT,
                citation = INSTRUMENT_NWDT,
                sample = "50",
            ),
            percent(RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT, sample = "15"),
            percent(
                RegulatoryParameterCatalog.MAX_EXTERNAL_BORROWING_TO_TOTAL_ASSETS_PCT,
                sample = "25",
            ),
            KeySample(
                RegulatoryParameterCatalog.AUTHORITY_LIMITS_REQUIRED,
                OWNER_DECISION,
                accepted = listOf("true", "false"),
                refused = listOf("\"true\"", "1", "null"),
            ),
            KeySample(
                RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION,
                OWNER_DECISION,
                accepted = listOf("\"FOLLOWING\"", "\"UNADJUSTED\""),
                refused = listOf("\"NEXT_DAY\"", "[\"FOLLOWING\"]", "\"following\""),
            ),
            KeySample(
                RegulatoryParameterCatalog.WEEKEND_DAYS,
                DECISION,
                accepted =
                    listOf(
                        """["SATURDAY","SUNDAY"]""",
                        "[]",
                        """["SUNDAY","SATURDAY"]""",
                        SIX_DAYS,
                    ),
                refused =
                    listOf(
                        "\"SATURDAY\"",
                        """["FUNDAY"]""",
                        """["SATURDAY","SATURDAY"]""",
                        SEVEN_DAYS,
                    ),
            ),
            KeySample(
                RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES,
                SCHEMES_DECISION,
                accepted = listOf("""["CASH_FLOW","EQUITY_COMPONENT"]""", "[]"),
                refused =
                    listOf(
                        """["NOTES"]""",
                        // No pack has a return line yet (#525): E8 admits it with the lines.
                        """["RETURN_LINE"]""",
                        """["CASH_FLOW","CASH_FLOW"]""",
                        "\"CASH_FLOW\"",
                    ),
            ),
            percent(
                RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS,
                citation = "GN 675 of 2019, reg 21",
            ),
            KeySample(
                RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE,
                OWNER_DECISION,
                accepted = listOf("\"NIDA\"", "\"IPRS\"", "\"MANUAL\""),
                refused = listOf("\"BRELA\"", "[\"NIDA\"]", "\"nida\""),
            ),
            KeySample(
                RegulatoryParameterCatalog.MEMBER_TAX_IDENTIFIER_REQUIRED,
                OWNER_DECISION,
                accepted = listOf("true", "false"),
                refused = listOf("\"true\"", "1", "null"),
            ),
            KeySample(
                RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS,
                OWNER_DECISION,
                accepted = listOf("""["PHOTO","ID_SCAN"]""", """["SIGNATURE"]"""),
                refused = listOf("""["MANDATE"]""", "\"PHOTO\"", "[]"),
            ),
            KeySample(
                RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS,
                OWNER_DECISION,
                accepted =
                    listOf(
                        """["REGISTRATION_CERTIFICATE","MANDATE"]""",
                        """["MANDATE","ADMISSION_PERMISSION"]""",
                    ),
                refused = listOf("""["PHOTO"]""", "\"MANDATE\"", "[]"),
            ),
            KeySample(
                RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS,
                OWNER_DECISION,
                accepted = listOf("""["REGISTRATION_NUMBER","TAX_ID"]"""),
                refused = listOf("""["PHONE"]""", "\"TAX_ID\"", "[]"),
            ),
            KeySample(
                RegulatoryParameterCatalog.KYC_REFRESH_MONTHS,
                OWNER_DECISION,
                accepted = listOf("12", "1", "1200"),
                refused = listOf("0", "1201", "\"12\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.DATA_SUBJECT_RESPONSE_DAYS,
                OWNER_DECISION,
                accepted = listOf("30", "1", "3650"),
                refused = listOf("0", "3651", "\"30\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS,
                "LN 82 of 2020, reg 23(6)",
                accepted = listOf("60", "1", "365"),
                refused = listOf("0", "366", "\"60\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS,
                "LN 82 of 2020, reg 27(1)",
                accepted = listOf("12", "1", "120"),
                refused = listOf("0", "121", "\"12\"", "1.5"),
            ),
            flag(RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED, INSTRUMENT_NWDT),
            flag(RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE, OWNER_DECISION),
            flag(
                RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL,
                OWNER_DECISION,
            ),
            percent(
                RegulatoryParameterCatalog.MAX_SHARE_OWNERSHIP_PERCENT,
                citation = INSTRUMENT_NWDT,
                sample = "20",
            ),
            flag(RegulatoryParameterCatalog.SHARE_TRANSFER_ALLOWED, OWNER_DECISION),
            KeySample(
                RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS,
                OWNER_DECISION,
                accepted = listOf("24", "0", "1200"),
                refused = listOf("-1", "1201", "\"24\"", "1.5"),
            ),
            flag(RegulatoryParameterCatalog.DIVIDEND_REQUIRES_REGULATOR_APPROVAL, OWNER_DECISION),
            percent(
                RegulatoryParameterCatalog.DIVIDEND_WITHHOLDING_TAX_PERCENT,
                sample = "10",
            ),
            KeySample(
                RegulatoryParameterCatalog.SHARE_OFFSET_NOTICE_DAYS,
                OWNER_DECISION,
                accepted = listOf("14", "0", "3650"),
                refused = listOf("-1", "3651", "\"14\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.DIVIDEND_ALLOWED_BASES,
                OWNER_DECISION,
                accepted =
                    listOf(
                        """["YEAR_END_BALANCE"]""",
                        """["YEAR_END_BALANCE","WEIGHTED_AVERAGE"]""",
                    ),
                refused = listOf("""["MONTHLY"]""", "\"YEAR_END_BALANCE\"", "[]"),
            ),
            KeySample(
                RegulatoryParameterCatalog.DEPOSIT_PRODUCT_TYPES_ALLOWED,
                OWNER_DECISION,
                accepted = listOf("""["MEMBER_DEPOSIT"]""", """["MEMBER_DEPOSIT","FIXED"]"""),
                refused = listOf("""["CURRENT"]""", "\"ORDINARY\"", "[]"),
            ),
            flag(RegulatoryParameterCatalog.MEMBER_TO_MEMBER_TRANSFER_ALLOWED, OWNER_DECISION),
            flag(RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED, OWNER_DECISION),
            KeySample(
                RegulatoryParameterCatalog.LOAN_MAX_TERM_MONTHS,
                OWNER_DECISION,
                accepted = listOf("1", "60", "480"),
                refused = listOf("0", "481", "\"60\"", "1.5"),
            ),
            flag(RegulatoryParameterCatalog.LOAN_PREPAYMENT_CHARGE_ALLOWED, OWNER_DECISION),
            KeySample(
                RegulatoryParameterCatalog.LOAN_SECURITY_RULE,
                OWNER_DECISION,
                accepted = listOf("\"NONE\"", "\"PARTIAL\"", "\"FULL\""),
                refused = listOf("\"SOME\"", """["FULL"]""", "true"),
            ),
            flag(RegulatoryParameterCatalog.LOAN_PRODUCT_NEEDS_AUTHORITY, OWNER_DECISION),
            flag(RegulatoryParameterCatalog.DELINQUENT_INTEREST_CAPPED, OWNER_DECISION),
            KeySample(
                RegulatoryParameterCatalog.LOAN_DELINQUENT_AFTER_DAYS,
                OWNER_DECISION,
                accepted = listOf("1", "60", "365"),
                refused = listOf("0", "366", "\"60\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS,
                OWNER_DECISION,
                accepted = listOf("""["PURPOSE","INCOME"]""", """["OTHER_LOANS"]"""),
                refused = listOf("""["HOBBIES"]""", "\"PURPOSE\"", "[]"),
            ),
            KeySample(
                RegulatoryParameterCatalog.LOAN_DECISION_DAYS,
                OWNER_DECISION,
                accepted = listOf("1", "7", "14"),
                refused = listOf("0", "366", "\"14\"", "1.5"),
            ),
            flag(RegulatoryParameterCatalog.LOAN_REFUSED_WHILE_IN_DEFAULT, OWNER_DECISION),
            percent(
                RegulatoryParameterCatalog.SINGLE_BORROWER_SECURED_PERCENT,
                sample = "10",
            ),
            percent(
                RegulatoryParameterCatalog.SINGLE_BORROWER_OTHER_PERCENT,
                sample = "5",
            ),
            percent(
                RegulatoryParameterCatalog.INTEREST_WITHHOLDING_TAX_PERCENT,
                sample = "15",
            ),
            *unclaimedSavings().toTypedArray(),
            KeySample(
                RegulatoryParameterCatalog.DEPOSIT_REFUND_MAX_DAYS,
                INSTRUMENT_NWDT,
                accepted = listOf("60", "1", "3650"),
                refused = listOf("0", "3651", "\"60\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.DEPOSIT_OFFSET_NOTICE_DAYS,
                OWNER_DECISION,
                accepted = listOf("14", "0", "3650"),
                refused = listOf("-1", "3651", "\"14\"", "1.5"),
            ),
            percent(
                RegulatoryParameterCatalog.SHARE_BUILDUP_INITIAL_PERCENT,
                citation = INSTRUMENT_NWDT,
                sample = "50",
            ),
            KeySample(
                RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS,
                OWNER_DECISION,
                accepted = listOf("24", "0", "1200"),
                refused = listOf("-1", "1201", "\"24\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS,
                OWNER_DECISION,
                accepted = listOf("2", "1", "30"),
                refused = listOf("0", "31", "\"2\"", "1.5"),
            ),
            KeySample(
                RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS,
                OWNER_DECISION,
                accepted = listOf("7", "1", "60"),
                refused = listOf("0", "61", "\"7\"", "1.5"),
            ),
        )

    /**
     * A version carrying every key [licenceClass] requires, each with a valid value of its market
     * (the Tanzanian classes in TZS and Africa/Dar_es_Salaam, the Kenyan ones in KES and
     * Africa/Nairobi).
     */
    fun validVersion(licenceClass: String): List<ProposedParameter> {
        val tanzanian =
            licenceClass == RegulatoryLicenceClasses.TIER3A ||
                licenceClass == RegulatoryLicenceClasses.TIER3B
        return RegulatoryParameterCatalog.definitions
            .filter { licenceClass in it.requiredFor }
            .map { definition ->
                ProposedParameter(
                    parameterKey = definition.key,
                    valueType = null,
                    valueJson = valueOf(definition.key, tanzanian),
                    sourceCitation = samples.single { it.key == definition.key }.citation,
                )
            }
    }

    private fun valueOf(
        key: String,
        tanzanian: Boolean,
    ): String {
        val currency = if (tanzanian) "TZS" else "KES"
        val zone = if (tanzanian) "Africa/Dar_es_Salaam" else "Africa/Nairobi"
        return when (key) {
            RegulatoryParameterCatalog.MARKET_CURRENCY -> {
                "\"$currency\""
            }

            RegulatoryParameterCatalog.MARKET_TIMEZONE -> {
                "\"$zone\""
            }

            RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT -> {
                """{"amount":"10000000","currency":"$currency"}"""
            }

            else -> {
                samples.single { it.key == key }.accepted.first()
            }
        }
    }
}
