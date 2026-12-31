package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.CitationForm.DECISION
import com.finaxis.platform.regulatory.application.catalog.CitationForm.INSTRUMENT
import com.finaxis.platform.regulatory.application.policy.BusinessDayConvention
import com.finaxis.platform.regulatory.application.policy.EntityDocument
import com.finaxis.platform.regulatory.application.policy.EntityIdentifier
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import com.finaxis.platform.regulatory.application.policy.IndividualDocument
import com.finaxis.platform.regulatory.application.policy.MemberIdentityDocument
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal
import java.time.DayOfWeek

/**
 * The forty definitions of the v1 catalogue (#506, `docs/database/regulatory-erd.md`, "The
 * keys"). A key's required licence classes follow #506 decision F: only where a primary text
 * states the value (`VERIFIED`) or the owner signed it off; the identity currency and time zone
 * are required everywhere. A `GAP` key is defined but required nowhere.
 */
internal object RegulatoryParameterEntries {
    private val TIER3 = setOf(RegulatoryLicenceClasses.TIER3A, RegulatoryLicenceClasses.TIER3B)
    private val NWDT = setOf(RegulatoryLicenceClasses.NWDT)
    private val TIER3_AND_NWDT = TIER3 + NWDT
    private val EVERY_CLASS = RegulatoryLicenceClasses.ALL
    private const val EPIC = "E0"
    private val PERCENT_MINIMUM = BigDecimal.ZERO
    private val PERCENT_MAXIMUM = BigDecimal("100")

    // Sanity bounds that keep date arithmetic sane, not regulatory figures.
    private val MAXIMUM_REFRESH_MONTHS = BigDecimal("1200")
    private val MAXIMUM_HOLDING_MONTHS = BigDecimal("1200")
    private val MAXIMUM_OFFSET_NOTICE_DAYS = BigDecimal("3650")
    private val MAXIMUM_REFUND_DAYS = BigDecimal("3650")
    private val MAXIMUM_RESPONSE_DAYS = BigDecimal("3650")
    private val MAXIMUM_UNCLAIMED_NOTICE_DAYS = BigDecimal("3650")

    // Business days, each of them asked of the calendar.
    private val MAXIMUM_RESOLVE_DAYS = BigDecimal("30")
    private val MAXIMUM_ESCALATE_DAYS = BigDecimal("60")

    /** The widest values a by-law itself may state. */
    private val MAXIMUM_NOTICE_DAYS = BigDecimal("365")
    private val MAXIMUM_DORMANCY_MONTHS = BigDecimal("120")

    private val supportedLanguages =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.SUPPORTED_LANGUAGES,
            valueType = RegulatoryParameterValueType.LANGUAGE_LIST,
            unit = "ISO 639-1",
            owningEpic = EPIC,
            description = "The languages a tenant may present its documents in.",
            citationForms = setOf(DECISION),
            requiredFor = EVERY_CLASS,
            minimumItems = 1,
            maximumItems = 10,
        )

    private val defaultLanguage =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.DEFAULT_LANGUAGE,
            valueType = RegulatoryParameterValueType.LANGUAGE,
            unit = "ISO 639-1",
            owningEpic = EPIC,
            description = "The language a tenant's documents default to.",
            citationForms = setOf(DECISION),
            requiredFor = EVERY_CLASS,
        )

    private val marketCurrency =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.MARKET_CURRENCY,
            valueType = RegulatoryParameterValueType.CURRENCY,
            unit = "ISO 4217",
            owningEpic = EPIC,
            description = "The currency of the market, in which every money value is stated.",
            citationForms = setOf(INSTRUMENT),
            requiredFor = EVERY_CLASS,
        )

    private val marketTimezone =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.MARKET_TIMEZONE,
            valueType = RegulatoryParameterValueType.TIMEZONE,
            unit = "IANA",
            owningEpic = EPIC,
            description = "The time zone of the market, which dates the business day.",
            citationForms = setOf(INSTRUMENT),
            requiredFor = EVERY_CLASS,
        )

    private val memberIdentityDocument =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "",
            owningEpic = EPIC,
            description = "The identity documents a member may register with, any one of them.",
            citationForms = setOf(INSTRUMENT, DECISION),
            list = true,
            maximumItems = MemberIdentityDocument.entries.size,
            allowedValues = MemberIdentityDocument.entries.map { it.name },
        )

    private val financialYearStart =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.FINANCIAL_YEAR_START,
            valueType = RegulatoryParameterValueType.MONTH_DAY,
            unit = "dd-MM",
            owningEpic = EPIC,
            description = "The day and month a financial year starts, for accounts and reports.",
            citationForms = setOf(INSTRUMENT),
            requiredFor = TIER3,
        )

    private val minCoreCapitalAmount =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT,
            valueType = RegulatoryParameterValueType.MONEY,
            unit = "money",
            owningEpic = EPIC,
            description =
                "The core capital a SACCO must hold at all times, in the market " +
                    "currency.",
            citationForms = setOf(INSTRUMENT),
            requiredFor = TIER3_AND_NWDT,
        )

    private val minCoreCapitalToTotalAssets =
        percent(
            key = RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT,
            description = "The minimum core capital as a percentage of total assets.",
            requiredFor = TIER3_AND_NWDT,
        )

    private val minInstitutionalCapitalToTotalAssets =
        percent(
            key = RegulatoryParameterCatalog.MIN_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT,
            description = "The minimum institutional capital as a percentage of total assets.",
            requiredFor = TIER3,
        )

    private val minNetInstitutionalCapitalToTotalAssets =
        percent(
            key = RegulatoryParameterCatalog.MIN_NET_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT,
            description = "The minimum net institutional capital as a percentage of total assets.",
            requiredFor = TIER3,
        )

    private val minCoreCapitalToDeposits =
        percent(
            key = RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_DEPOSITS_PCT,
            description =
                "The minimum core capital as a percentage of non-withdrawable deposits " +
                    "(LN 82 reg 11(1)(c)). The Kenyan deposit-taking base is not yet read.",
            requiredFor = NWDT,
        )

    private val minRetainedAndReservesShare =
        percent(
            key = RegulatoryParameterCatalog.MIN_RETAINED_AND_RESERVES_SHARE_OF_CORE_CAPITAL_PCT,
            description =
                "The minimum share of core capital held as retained earnings and " +
                    "disclosed reserves (LN 82 reg 11(1)(b) proviso).",
            requiredFor = NWDT,
        )

    private val minLiquidityRatio =
        percent(
            key = RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT,
            description =
                "The minimum liquidity ratio as a percentage. Its base is " +
                    "\"members' total deposits, savings, short term borrowings and other short " +
                    "term liabilities\" under GN 675 reg 46(1), and \"non-withdrawable deposits " +
                    "and short-term liabilities\" under LN 82 reg 14(3).",
            requiredFor = TIER3_AND_NWDT,
        )

    private val maxExternalBorrowing =
        percent(
            key = RegulatoryParameterCatalog.MAX_EXTERNAL_BORROWING_TO_TOTAL_ASSETS_PCT,
            description = "The maximum external borrowing as a percentage of total assets.",
            requiredFor = TIER3_AND_NWDT,
        )

    private val authorityLimitsRequired =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.AUTHORITY_LIMITS_REQUIRED,
            valueType = RegulatoryParameterValueType.BOOLEAN,
            unit = "",
            owningEpic = EPIC,
            description =
                "Whether the pack makes tenant authority limits (`authority_limit`, W5) " +
                    "mandatory; the go-live checklist reads it (ADR 0060 D10).",
            citationForms = setOf(INSTRUMENT, DECISION),
        )

    private val businessDayConvention =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "strategy",
            owningEpic = EPIC,
            description = "How a date that falls on a non-business day moves (ADR 0060 D6).",
            citationForms = setOf(DECISION),
            allowedValues = BusinessDayConvention.entries.map { it.name },
        )

    private val weekendDays =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.WEEKEND_DAYS,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "ISO day names",
            owningEpic = EPIC,
            description = "The days of the week that are not business days.",
            citationForms = setOf(DECISION),
            list = true,
            minimumItems = 0,
            maximumItems = 6,
            allowedValues = DayOfWeek.entries.map { it.name },
        )

    private val requiredClassificationSchemes =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "scheme names",
            owningEpic = "E1",
            description = "The classification schemes every postable account must carry.",
            citationForms = setOf(DECISION),
            list = true,
            minimumItems = 0,
            maximumItems = 2,
            // RETURN_LINE is added with the first return line (E8): a version requiring a scheme
            // with no line would refuse every account submission (ADR 0061).
            allowedValues = listOf("CASH_FLOW", "EQUITY_COMPONENT"),
        )

    private val reserveTransferMinOfSurplus =
        percent(
            key = RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS,
            description =
                "The minimum share of a year's surplus transferred to the statutory reserve.",
            requiredFor = emptySet(),
            owningEpic = "E1",
        )

    private val identityVerificationSource =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "",
            owningEpic = "E2",
            description = "The source that verifies a member's identity (ADR 0062 D8).",
            citationForms = setOf(INSTRUMENT, DECISION),
            allowedValues = IdentityVerificationSource.entries.map { it.name },
        )

    private val memberTaxIdentifierRequired =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.MEMBER_TAX_IDENTIFIER_REQUIRED,
            valueType = RegulatoryParameterValueType.BOOLEAN,
            unit = "",
            owningEpic = "E2",
            description = "Whether an individual member must give a tax number (ADR 0062 P3).",
            citationForms = setOf(INSTRUMENT, DECISION),
        )

    private val individualRequiredDocuments =
        memberList(
            key = RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS,
            description = "The documents an individual member's application must hold.",
            allowedValues = IndividualDocument.entries.map { it.name },
        )

    private val entityRequiredDocuments =
        memberList(
            key = RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS,
            description = "The documents a group or company member's application must hold.",
            allowedValues = EntityDocument.entries.map { it.name },
        )

    private val entityRequiredIdentifiers =
        memberList(
            key = RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS,
            description =
                "The identifiers a group or company member must give. A joint member needs " +
                    "neither a registration number nor a tax number.",
            allowedValues = EntityIdentifier.entries.map { it.name },
        )

    private val kycRefreshMonths =
        period(
            key = RegulatoryParameterCatalog.KYC_REFRESH_MONTHS,
            unit = "months",
            description = "The months between reviews of a member's KYC.",
            maximum = MAXIMUM_REFRESH_MONTHS,
        )

    private val dataSubjectResponseDays =
        period(
            key = RegulatoryParameterCatalog.DATA_SUBJECT_RESPONSE_DAYS,
            unit = "days",
            description = "The days within which a data-subject request is answered.",
            maximum = MAXIMUM_RESPONSE_DAYS,
        )

    private val maxExitNoticeDays =
        period(
            key = RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS,
            unit = "days",
            description = "The most days a by-law may make a voluntary exit wait.",
            maximum = MAXIMUM_NOTICE_DAYS,
            citationForms = setOf(INSTRUMENT),
        )

    private val minDormancyMonths =
        period(
            key = RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS,
            unit = "months",
            description = "The fewest months without activity a by-law may set before dormancy.",
            maximum = MAXIMUM_DORMANCY_MONTHS,
            citationForms = setOf(INSTRUMENT),
        )

    private val shareRefundAllowed =
        shareSwitch(
            key = RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED,
            description = "Whether a member's shares may be refunded.",
        )

    private val compulsorySharesSeizable =
        shareSwitch(
            key = RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE,
            description = "Whether compulsory shares may be set off against a member's debt.",
        )

    private val shareTermsIncreaseRequiresApproval =
        shareSwitch(
            key = RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL,
            description =
                "Whether raising a share's par value or minimum needs the regulator's approval.",
        )

    private val maxShareOwnershipPercent =
        percent(
            key = RegulatoryParameterCatalog.MAX_SHARE_OWNERSHIP_PERCENT,
            description = "The most of a society's share capital one member may hold.",
            requiredFor = emptySet(),
            owningEpic = "E3",
        )

    private val shareTransferAllowed =
        shareSwitch(
            key = RegulatoryParameterCatalog.SHARE_TRANSFER_ALLOWED,
            description = "Whether a member may transfer shares to another member.",
        )

    private val shareTransferMinHoldingMonths =
        period(
            key = RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS,
            unit = "months",
            description = "The months a member holds shares before transferring them.",
            maximum = MAXIMUM_HOLDING_MONTHS,
        ).copy(owningEpic = "E3", minimum = BigDecimal.ZERO)

    private val shareOffsetNoticeDays =
        period(
            key = RegulatoryParameterCatalog.SHARE_OFFSET_NOTICE_DAYS,
            unit = "days",
            description = "The days of notice before a member's shares pay their loan.",
            maximum = MAXIMUM_OFFSET_NOTICE_DAYS,
        ).copy(owningEpic = "E3", minimum = BigDecimal.ZERO)

    private val dividendAllowedBases =
        memberList(
            key = RegulatoryParameterCatalog.DIVIDEND_ALLOWED_BASES,
            description = "The bases a dividend may be worked out on.",
            allowedValues = listOf("YEAR_END_BALANCE", "WEIGHTED_AVERAGE"),
        ).copy(owningEpic = "E3")

    private val depositProductTypesAllowed =
        memberList(
            key = RegulatoryParameterCatalog.DEPOSIT_PRODUCT_TYPES_ALLOWED,
            description = "The types of deposit product a society may offer.",
            allowedValues =
                listOf(
                    "MEMBER_DEPOSIT",
                    "ORDINARY",
                    "TARGET",
                    "CHILDREN",
                    "HOLIDAY",
                    "FIXED",
                    "CALL",
                ),
        ).copy(owningEpic = "E5")

    private val memberToMemberTransferAllowed =
        shareSwitch(
            key = RegulatoryParameterCatalog.MEMBER_TO_MEMBER_TRANSFER_ALLOWED,
            description = "Whether a member's savings may move to another member's account.",
        ).copy(owningEpic = "E5")

    private val interestWithholdingTaxPercent =
        percent(
            key = RegulatoryParameterCatalog.INTEREST_WITHHOLDING_TAX_PERCENT,
            description = "The tax withheld from the interest on a member's deposits.",
            requiredFor = emptySet(),
            owningEpic = "E5",
        )

    private val savingsDormancyMonths =
        savingsMonths(
            key = RegulatoryParameterCatalog.SAVINGS_DORMANCY_MONTHS,
            description = "The most months of silence before savings are dormant.",
        )

    private val unclaimedAfterMonths =
        savingsMonths(
            key = RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS,
            description = "The months after which savings nobody claims are presumed unclaimed.",
        )

    private val unclaimedAfterMonthsRenewingTerm =
        savingsMonths(
            key = RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS_RENEWING_TERM,
            description = "The same for a fixed deposit that renewed itself, from its first end.",
        )

    private val unclaimedDestination =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.UNCLAIMED_DESTINATION,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "",
            owningEpic = "E5",
            description = "Where unclaimed savings go.",
            citationForms = setOf(INSTRUMENT, DECISION),
            allowedValues = listOf("AUTHORITY", "SOCIETY_RESERVE"),
        )

    private val unclaimedNoticeDays =
        period(
            key = RegulatoryParameterCatalog.UNCLAIMED_NOTICE_DAYS,
            unit = "days",
            description = "The days of notice before unclaimed savings go to their destination.",
            maximum = MAXIMUM_UNCLAIMED_NOTICE_DAYS,
        ).copy(owningEpic = "E5")

    private val unclaimedNeedsGeneralMeeting =
        shareSwitch(
            key = RegulatoryParameterCatalog.UNCLAIMED_NEEDS_GENERAL_MEETING,
            description = "Whether the general meeting agrees before unclaimed savings go.",
        ).copy(owningEpic = "E5")

    private val depositRefundMaxDays =
        period(
            key = RegulatoryParameterCatalog.DEPOSIT_REFUND_MAX_DAYS,
            unit = "days",
            description = "The days within which a member who leaves gets their deposits back.",
            maximum = MAXIMUM_REFUND_DAYS,
        ).copy(owningEpic = "E5")

    private val depositOffsetNoticeDays =
        period(
            key = RegulatoryParameterCatalog.DEPOSIT_OFFSET_NOTICE_DAYS,
            unit = "days",
            description = "The days of notice before a member's deposits pay their loan.",
            maximum = MAXIMUM_OFFSET_NOTICE_DAYS,
        ).copy(owningEpic = "E5", minimum = BigDecimal.ZERO)

    private val shareBuildupInitialPercent =
        percent(
            key = RegulatoryParameterCatalog.SHARE_BUILDUP_INITIAL_PERCENT,
            description = "The part of the minimum share capital a member pays at admission.",
            requiredFor = emptySet(),
            owningEpic = "E3",
        )

    private val shareBuildupMonths =
        period(
            key = RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS,
            unit = "months",
            description =
                "The most months from the first payment to pay the minimum share capital in full.",
            maximum = MAXIMUM_HOLDING_MONTHS,
        ).copy(owningEpic = "E3", minimum = BigDecimal.ZERO)

    private val dividendRequiresRegulatorApproval =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.DIVIDEND_REQUIRES_REGULATOR_APPROVAL,
            valueType = RegulatoryParameterValueType.BOOLEAN,
            unit = "",
            owningEpic = "E3",
            description = "Whether the regulator approves a dividend before it is paid.",
            citationForms = setOf(INSTRUMENT, DECISION),
        )

    private val dividendWithholdingTaxPercent =
        percent(
            key = RegulatoryParameterCatalog.DIVIDEND_WITHHOLDING_TAX_PERCENT,
            description = "The tax withheld from a member's dividend.",
            requiredFor = emptySet(),
            owningEpic = "E3",
        )

    private val reconciliationResolveDays =
        period(
            key = RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS,
            unit = "days",
            description = "The business days to explain money that does not match.",
            maximum = MAXIMUM_RESOLVE_DAYS,
        ).copy(owningEpic = "E4")

    private val reconciliationEscalateDays =
        period(
            key = RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS,
            unit = "days",
            description = "The business days after which unexplained money is escalated.",
            maximum = MAXIMUM_ESCALATE_DAYS,
        ).copy(owningEpic = "E4")

    private val loanCommitteeRequired =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED,
            valueType = RegulatoryParameterValueType.BOOLEAN,
            unit = "",
            owningEpic = "E6",
            description = "Whether a committee has to approve every loan.",
            citationForms = setOf(INSTRUMENT, DECISION),
        )

    /** Every v1 definition, in the ERD's order. Last, so the definitions above are set first. */
    val all: List<RegulatoryParameterDefinition> =
        listOf(
            supportedLanguages,
            defaultLanguage,
            marketCurrency,
            marketTimezone,
            memberIdentityDocument,
            financialYearStart,
            minCoreCapitalAmount,
            minCoreCapitalToTotalAssets,
            minInstitutionalCapitalToTotalAssets,
            minNetInstitutionalCapitalToTotalAssets,
            minCoreCapitalToDeposits,
            minRetainedAndReservesShare,
            minLiquidityRatio,
            maxExternalBorrowing,
            authorityLimitsRequired,
            businessDayConvention,
            weekendDays,
            requiredClassificationSchemes,
            reserveTransferMinOfSurplus,
            identityVerificationSource,
            memberTaxIdentifierRequired,
            individualRequiredDocuments,
            entityRequiredDocuments,
            entityRequiredIdentifiers,
            kycRefreshMonths,
            dataSubjectResponseDays,
            maxExitNoticeDays,
            minDormancyMonths,
            shareRefundAllowed,
            compulsorySharesSeizable,
            shareTermsIncreaseRequiresApproval,
            maxShareOwnershipPercent,
            shareTransferAllowed,
            shareTransferMinHoldingMonths,
            shareOffsetNoticeDays,
            dividendAllowedBases,
            shareBuildupInitialPercent,
            shareBuildupMonths,
            dividendRequiresRegulatorApproval,
            dividendWithholdingTaxPercent,
            reconciliationResolveDays,
            reconciliationEscalateDays,
            depositProductTypesAllowed,
            memberToMemberTransferAllowed,
            interestWithholdingTaxPercent,
            savingsDormancyMonths,
            unclaimedAfterMonths,
            unclaimedAfterMonthsRenewingTerm,
            unclaimedDestination,
            unclaimedNoticeDays,
            unclaimedNeedsGeneralMeeting,
            depositRefundMaxDays,
            depositOffsetNoticeDays,
            loanCommitteeRequired,
        )

    /** A number of months that the law on dormant and unclaimed savings states (#599). */
    private fun savingsMonths(
        key: String,
        description: String,
    ) = period(key, unit = "months", description = description, maximum = MAXIMUM_HOLDING_MONTHS)
        .copy(owningEpic = "E5")

    /** A non-empty set of members that E2 asks of a member's application. */
    private fun memberList(
        key: String,
        description: String,
        allowedValues: List<String>,
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.ENUM,
        unit = "",
        owningEpic = "E2",
        description = description,
        citationForms = setOf(INSTRUMENT, DECISION),
        list = true,
        maximumItems = allowedValues.size,
        allowedValues = allowedValues,
    )

    /** A whole number of months or days, from 1 to [maximum]. */
    private fun period(
        key: String,
        unit: String,
        description: String,
        maximum: BigDecimal,
        citationForms: Set<CitationForm> = setOf(INSTRUMENT, DECISION),
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.INTEGER,
        unit = unit,
        owningEpic = "E2",
        description = description,
        citationForms = citationForms,
        minimum = BigDecimal.ONE,
        maximum = maximum,
    )

    /** A share rule (#553): on or off, set by an instrument or by the owner's decision. */
    private fun shareSwitch(
        key: String,
        description: String,
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.BOOLEAN,
        unit = "",
        owningEpic = "E3",
        description = description,
        citationForms = setOf(INSTRUMENT, DECISION),
    )

    /** A percentage in the closed range 0 to 100, cited to an instrument only. */
    private fun percent(
        key: String,
        description: String,
        requiredFor: Set<String>,
        owningEpic: String = EPIC,
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.PERCENT,
        unit = "%",
        owningEpic = owningEpic,
        description = description,
        citationForms = setOf(INSTRUMENT),
        requiredFor = requiredFor,
        minimum = PERCENT_MINIMUM,
        maximum = PERCENT_MAXIMUM,
    )
}
