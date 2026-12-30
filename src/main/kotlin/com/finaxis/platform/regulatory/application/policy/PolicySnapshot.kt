package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId
import java.util.Collections
import java.util.Currency
import java.util.UUID

/**
 * The approved values of one regulatory pack version, read once and immutable (ADR 0060 W3, #510).
 * A consumer stores [packVersionId] with any result it persists (D4); the version number and start
 * are the evidence of which approval it read. The values are read only through the accessors, one
 * per catalogue key, each returning its typed value or refusing with `regulatory.parameter_missing`
 * when the version in force does not hold the key (Q15).
 *
 * A snapshot holds no pack, market, regulator or licence class, so a consumer cannot branch on
 * them (D6). It is built only by `PolicySnapshots.of`, the one place that decodes a version's
 * parameters. Every field is final and every collection is unmodifiable; there is no `copy`.
 *
 * Accessors are functions, not properties, because they throw. They are grouped to stay within
 * detekt's `allowedFunctionsPerClass`: the member identity and KYC keys are on [identity], the
 * share rules on [shares], the deposit rules on [deposits], the loan rules on [lending], how long
 * money may wait unexplained on [reconciliation], and a further group gets a view of its own.
 */
class PolicySnapshot internal constructor(
    /** The approved version the values were read from (ADR 0060 D4). */
    val packVersionId: UUID,
    /**
     * The version's pack: an opaque id, used to find pack-keyed reference data such as reporting
     * lines. It is never a code, and no consumer may branch on it (ADR 0061 A4).
     */
    val packId: UUID,
    /** The version number the approval recorded for the pack. */
    val versionNumber: Int,
    /** The first day the version governs. */
    val effectiveFrom: LocalDate,
    values: Map<String, Any>,
) {
    private val values: Map<String, Any> = Collections.unmodifiableMap(values.toMap())

    /** The member identity and KYC keys. */
    val identity: IdentityPolicy = IdentityPolicy(this.values)

    /** The legal limits on a society's by-laws. */
    val bylaws: BylawLimitsPolicy = BylawLimitsPolicy(this.values)

    /** The rules on member shares (ADR 0064 S3). */
    val shares: ShareTermsPolicy = ShareTermsPolicy(this.values)

    /** The rules on deposits and savings (ADR 0068 N1). */
    val deposits: DepositsPolicy = DepositsPolicy(this.values)

    /** The rules on loans (ADR 0069). */
    val lending: LendingPolicy = LendingPolicy(this.values)

    /** How long money that does not match may wait (ADR 0067 M8). */
    val reconciliation: ReconciliationPolicy = ReconciliationPolicy(this.values)

    /** The languages a tenant may present its documents in (ISO 639-1). */
    fun supportedLanguages(): List<String> =
        values.required(RegulatoryParameterCatalog.SUPPORTED_LANGUAGES)

    /** The language a tenant defaults to (ISO 639-1). */
    fun defaultLanguage(): String = values.required(RegulatoryParameterCatalog.DEFAULT_LANGUAGE)

    /** The currency of the market, every money value's currency (ISO 4217). */
    fun marketCurrency(): Currency = values.required(RegulatoryParameterCatalog.MARKET_CURRENCY)

    /** The time zone of the market (IANA). */
    fun marketTimezone(): ZoneId = values.required(RegulatoryParameterCatalog.MARKET_TIMEZONE)

    /** The day and month the financial year starts. */
    fun financialYearStart(): MonthDay =
        values.required(RegulatoryParameterCatalog.FINANCIAL_YEAR_START)

    /** The minimum core capital, as an amount in the market currency. */
    fun minCoreCapitalAmount(): RegulatoryMoney =
        values.required(RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT)

    /** The minimum core capital as a percentage of total assets. */
    fun minCoreCapitalToTotalAssetsPct(): BigDecimal =
        values.required(RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT)

    /** The minimum institutional capital as a percentage of total assets. */
    fun minInstitutionalCapitalToTotalAssetsPct(): BigDecimal =
        values.required(RegulatoryParameterCatalog.MIN_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT)

    /** The minimum net institutional capital as a percentage of total assets. */
    fun minNetInstitutionalCapitalToTotalAssetsPct(): BigDecimal =
        values.required(
            RegulatoryParameterCatalog.MIN_NET_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT,
        )

    /** The minimum core capital as a percentage of deposits. */
    fun minCoreCapitalToDepositsPct(): BigDecimal =
        values.required(RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_DEPOSITS_PCT)

    /** The minimum share of core capital held as retained earnings and reserves. */
    fun minRetainedAndReservesShareOfCoreCapitalPct(): BigDecimal =
        values.required(
            RegulatoryParameterCatalog.MIN_RETAINED_AND_RESERVES_SHARE_OF_CORE_CAPITAL_PCT,
        )

    /** The minimum liquidity ratio as a percentage. */
    fun minLiquidityRatioPct(): BigDecimal =
        values.required(RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT)

    /** The maximum external borrowing as a percentage of total assets. */
    fun maxExternalBorrowingToTotalAssetsPct(): BigDecimal =
        values.required(RegulatoryParameterCatalog.MAX_EXTERNAL_BORROWING_TO_TOTAL_ASSETS_PCT)

    /** Whether the pack makes tenant authority limits mandatory (ADR 0060 D10). */
    fun authorityLimitsRequired(): Boolean =
        values.required(RegulatoryParameterCatalog.AUTHORITY_LIMITS_REQUIRED)

    /** How a date on a non-business day moves. */
    fun businessDayConvention(): BusinessDayConvention =
        values.required(RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION)

    /** The days of the week that are non-business days; empty when the market has none. */
    fun weekendDays(): Set<DayOfWeek> = values.required(RegulatoryParameterCatalog.WEEKEND_DAYS)

    /** The names of the classification schemes every postable account must carry (ADR 0061 A5). */
    fun requiredClassificationSchemes(): Set<String> =
        values.required(RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES)

    /** The minimum share of a year's surplus transferred to the statutory reserve (ADR 0061). */
    fun reserveTransferMinOfSurplus(): BigDecimal =
        values.required(RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS)
}

/** The member identity and KYC keys of a [PolicySnapshot] (ADR 0062 P3). */
class IdentityPolicy internal constructor(
    private val values: Map<String, Any>,
) {
    /** The identity documents a member may register with, any one of them. */
    fun memberIdentityDocument(): Set<MemberIdentityDocument> =
        values.required(RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT)

    /** The source that verifies a member's identity; a consumer uses `MANUAL` when absent. */
    fun identityVerificationSource(): IdentityVerificationSource =
        values.required(RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE)

    /** Whether an individual member must give a tax number. */
    fun memberTaxIdentifierRequired(): Boolean =
        values.required(RegulatoryParameterCatalog.MEMBER_TAX_IDENTIFIER_REQUIRED)

    /** The documents an individual member's application must hold. */
    fun individualRequiredDocuments(): Set<IndividualDocument> =
        values.required(RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS)

    /** The documents a group or company member's application must hold. */
    fun entityRequiredDocuments(): Set<EntityDocument> =
        values.required(RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS)

    /** The identifiers a group or company member must give; a joint member needs none. */
    fun entityRequiredIdentifiers(): Set<EntityIdentifier> =
        values.required(RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS)

    /** The months between KYC reviews; a consumer sets no due date when absent. */
    fun kycRefreshMonths(): Long = values.required(RegulatoryParameterCatalog.KYC_REFRESH_MONTHS)

    /** The days to answer a data-subject request; the officer sets the date when absent. */
    fun dataSubjectResponseDays(): Long =
        values.required(RegulatoryParameterCatalog.DATA_SUBJECT_RESPONSE_DAYS)
}

/** How far the law lets a society's own by-laws go, as a [PolicySnapshot] states it (ADR 0062). */
class BylawLimitsPolicy internal constructor(
    private val values: Map<String, Any>,
) {
    /** The most days a voluntary exit may wait; a by-law may state fewer. */
    fun maxExitNoticeDays(): Long = values.required(RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS)

    /** The fewest months without activity before dormancy; a by-law may state more. */
    fun minDormancyMonths(): Long = values.required(RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS)

    /** The most months to pay the minimum share capital in full; a by-law may give fewer. */
    fun shareBuildupMonths(): Long =
        values.required(RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS)
}

/**
 * The decoded value of [key]. An absent key is the client's refusal (Q15); a present value of the
 * wrong type is a decoder fault, an internal error that names the key alone (decision I).
 */
internal inline fun <reified T : Any> Map<String, Any>.required(key: String): T {
    val value = this[key] ?: throw RegulatoryPolicyErrors.parameterMissing(key)
    return value as? T ?: throw RegulatoryPolicyErrors.parameterUndecodable(key)
}
