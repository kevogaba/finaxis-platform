package com.finaxis.platform.lifecycle.domain

import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.InvalidOperationException

/** Storage/validation kind of a tenant setting value. */
enum class TenantSettingValueType { STRING, BOOLEAN, INT, TIMEZONE, CURRENCY }

/**
 * One allowed tenant setting: its key, value kind, sensitivity, required authority scope, and the
 * human-facing [label], [description] and [group] a settings screen shows.
 */
data class TenantSettingDefinition(
    val key: String,
    val valueType: TenantSettingValueType,
    val sensitive: Boolean,
    val platformAdminOnly: Boolean,
    val defaultValue: String?,
    val label: String,
    val description: String,
    val group: String,
    /** For an `INT` setting, the smallest value a write may store; null for no bound but zero. */
    val minimum: Int? = null,
    /** For an `INT` setting, the largest value a write may store; null for no upper bound. */
    val maximum: Int? = null,
    /** For a `STRING` setting, the text a write must match in full; null for any. */
    val pattern: Regex? = null,
    /**
     * A maker-checker switch under ADR 0066: no ordinary write turns it off, only an approved
     * switch request does.
     */
    val guardedSwitch: Boolean = false,
) {
    /**
     * Whether a switch holding [stored] (null when unset) is on. A switch that is on by default is
     * turned off only by the literal `false`; one that is off by default (period close) is on only
     * for the literal `true`.
     */
    fun isOn(stored: String?): Boolean =
        if (defaultValue == "false") stored == "true" else stored != "false"

    /** [value] if it matches [pattern] in full; refused otherwise. */
    fun requirePattern(value: String): String {
        if (pattern?.matches(value) == false) {
            throw InvalidOperationException(
                safeDetail = "Setting $key has a value in the wrong form.",
            )
        }
        return value
    }
}

/** The setting that holds the wording version members consent to for one purpose (MG-16). */
private fun consentWording(
    key: String,
    label: String,
    purpose: String,
    group: String,
) = TenantSettingDefinition(
    key = key,
    valueType = TenantSettingValueType.STRING,
    sensitive = false,
    platformAdminOnly = false,
    defaultValue = null,
    label = label,
    description =
        "The version of the wording members read when they consent to $purpose: 1 to 40 " +
            "letters, digits, '.', '_' or '-'. An officer is offered it when recording a " +
            "consent. Unset, they type the version from the form.",
    group = group,
    pattern = Regex("[A-Za-z0-9._-]{1,40}"),
)

/**
 * Authoritative registry of the setup-level tenant settings this platform supports. Commands
 * validate keys and values against this catalog; arbitrary keys are rejected. See
 * `docs/operations/tenant-settings.md` for what is deliberately not a tenant setting.
 */
object TenantSettingCatalog {
    /**
     * The key of the read-only mirror of the organisation's `base_currency_code`. Lifecycle
     * refuses every write to it and answers its reads from the organisation column.
     */
    const val BASE_CURRENCY_KEY = "base_currency"

    /**
     * The time zone a new branch takes when its create request names none (#276). Unset, a new
     * branch takes the organisation's own time zone. It never governs the organisation's zone or
     * the business date.
     */
    const val DEFAULT_TIMEZONE_KEY = "default_timezone"

    /**
     * Whether the scheduled job advances the tenant's business date (#277). `false` unless the
     * tenant stores `true`; storing `true` needs `business_date.advance` as well as
     * `settings.update`, since it hands that act to the platform.
     */
    const val BUSINESS_DATE_AUTO_ADVANCE_KEY = "business_date_auto_advance_enabled"

    /** How many days a tenant's audit events are kept (#278); unset keeps them for good. */
    const val AUDIT_RETENTION_DAYS_KEY = "audit_retention_days"

    /**
     * The floor of `audit_retention_days` (#278, ADR 0042): seven years, the period most often
     * cited for financial records (FATF Recommendation 11 sets five as the minimum). A write below
     * it is refused, and the retention job never keeps less whatever is stored. Lowering it is a
     * compliance decision, so it is a reviewed constant, not configuration.
     */
    const val AUDIT_RETENTION_MINIMUM_DAYS: Int = 2555

    /** The ceiling of `audit_retention_days`: a century, past which "unset" is the honest value. */
    const val AUDIT_RETENTION_MAXIMUM_DAYS: Int = 36500

    /** Text before every member number (#532, ADR 0062 P7); unset by default. */
    const val MEMBER_NUMBER_PREFIX_KEY = "member_number_prefix"

    /** The fewest digits a member number is written with, zero-padded. */
    const val MEMBER_NUMBER_PADDING_KEY = "member_number_padding"

    /** Whether the member number carries the home branch's code; `false` unless stored `true`. */
    const val MEMBER_NUMBER_BRANCH_CODE_KEY = "member_number_includes_branch_code"

    /**
     * The years a former member's personal data is kept before it may be erased (#542); no
     * default, so erasure of a former member is refused until a tenant states it.
     */
    const val MEMBER_RETENTION_YEARS_KEY = "member_exited_retention_years"

    /**
     * Whether an approved change of a member's phone number sends a notice to the number they
     * held before (#545, decision 40). On unless stored `false`.
     */
    const val MEMBER_CONTACT_CHANGE_NOTICE_KEY = "member_contact_change_notice_enabled"

    /**
     * The account-role mapping set the entrance fee's posting rule resolves its roles with (#544);
     * no default, so a rule with roles is refused until a tenant states it.
     */
    const val MEMBER_FEE_MAPPING_SET_KEY = "member_fee_mapping_set_id"

    /**
     * The account-role mapping set of the tenant's tills and of the money it holds (#570, ADR
     * 0067 M2); no default, so cash cannot move until a tenant states it.
     */
    const val PAYMENTS_MAPPING_SET_KEY = "payments_mapping_set_id"

    /**
     * The notes and coins a till is counted in (#570), separated by commas; unset, any value the
     * currency can hold is counted.
     */
    const val CASH_DENOMINATIONS_KEY = "cash_denominations"

    /** Every payment comes through a receipt (#583, ADR 0067 M16); it is never turned off again. */
    const val PAYMENTS_THROUGH_RECEIPTS_KEY = "payments_through_receipts"

    /**
     * Whether a voluntary exit completes only with the member's signed request attached (#547,
     * decision 45). Off unless stored `true`; an exit read lists it as missing evidence, and the
     * completion of an exit (#547c) enforces it.
     */
    const val MEMBER_EXIT_SIGNED_REQUEST_KEY = "member_exit_signed_request_required"

    /** The version of the wording members consent to now, one key per purpose (MG-16). */
    const val CONSENT_WORDING_PROCESSING_KEY = "member_consent_wording_processing"

    /** As [CONSENT_WORDING_PROCESSING_KEY], for marketing messages. */
    const val CONSENT_WORDING_MARKETING_KEY = "member_consent_wording_marketing"

    /** As [CONSENT_WORDING_PROCESSING_KEY], for a credit reference bureau. */
    const val CONSENT_WORDING_CREDIT_BUREAU_KEY = "member_consent_wording_credit_bureau"

    private const val UUID_PATTERN =
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"

    /** One to thirty decimals of at most three places. */
    private const val DENOMINATIONS_PATTERN =
        "\\d{1,9}(\\.\\d{1,3})?(, ?\\d{1,9}(\\.\\d{1,3})?){0,29}"

    private const val MEMBER_NUMBER_PADDING_MAXIMUM = 12
    private const val MEMBER_RETENTION_MINIMUM_YEARS = 7
    private const val MEMBER_RETENTION_MAXIMUM_YEARS = 100

    private const val GROUP_MEMBERS = "Members"
    private const val GROUP_PAYMENTS = "Payments"
    private const val GROUP_GENERAL = "General"
    private const val GROUP_APPROVALS = "Approvals"
    private const val GROUP_BUSINESS_DATE = "Business date"
    private const val GROUP_AUDIT = "Audit"

    /**
     * Whether a membership approval keeps its maker-checker segregation (the inviter and the
     * invited user may not approve). `true` unless a tenant sets it to `false`.
     */
    const val MAKER_CHECKER_USER_INVITES_KEY = "require_maker_checker_for_user_invites"

    /**
     * Whether a branch approval keeps its maker-checker segregation (the creator, the submitter
     * on the platform route and anyone who amended the branch may not approve it). `true` unless
     * a tenant sets it to `false`.
     */
    const val MAKER_CHECKER_BRANCH_CREATION_KEY = "require_maker_checker_for_branch_creation"

    /**
     * Whether a fiscal-period close is a request one person makes and a second approves (#379,
     * ADR 0048). **The opposite polarity** to the two keys above: on only while the tenant stores
     * the literal `true`, because it adds a control that did not exist before it, and the owner's
     * default for it is off.
     */
    const val MAKER_CHECKER_PERIOD_CLOSE_KEY = "require_maker_checker_for_period_close"

    private val definitions0 =
        listOf(
            TenantSettingDefinition(
                key = DEFAULT_TIMEZONE_KEY,
                valueType = TenantSettingValueType.TIMEZONE,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Default time zone",
                description =
                    "The time zone a new branch takes when it is created without one. Unset, a " +
                        "new branch takes the organisation's own time zone, which alone decides " +
                        "the business date.",
                group = GROUP_GENERAL,
            ),
            TenantSettingDefinition(
                key = BASE_CURRENCY_KEY,
                valueType = TenantSettingValueType.CURRENCY,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Base currency",
                description =
                    "The currency the ledger posts in. Read-only: it mirrors the organisation's " +
                        "base currency and cannot be changed here.",
                group = GROUP_GENERAL,
            ),
            TenantSettingDefinition(
                key = MAKER_CHECKER_USER_INVITES_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "true",
                label = "Require maker-checker for user invitations",
                description =
                    "When on, the person who invited a member and the invited user cannot " +
                        "approve the membership. Turning it off lets them; each such approval is " +
                        "audited as high severity. The platform checker is never relaxed. " +
                        "Turning it off needs a second person.",
                group = GROUP_APPROVALS,
                guardedSwitch = true,
            ),
            TenantSettingDefinition(
                key = MAKER_CHECKER_BRANCH_CREATION_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "true",
                label = "Require maker-checker for branch creation",
                description =
                    "When on, the person who created a branch and anyone who amended it cannot " +
                        "approve it. Turning it off lets them; each such approval is audited as " +
                        "high severity. The platform checker is never relaxed. Turning it off " +
                        "needs a second person.",
                group = GROUP_APPROVALS,
                guardedSwitch = true,
            ),
            TenantSettingDefinition(
                key = MAKER_CHECKER_PERIOD_CLOSE_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "false",
                label = "Require a second person to close a fiscal period",
                description =
                    "When on, a fiscal period is closed only by approving a close request, and " +
                        "the person who asked cannot approve it. Off, a period may still be " +
                        "closed directly, unless a close request for it is waiting. Turning it " +
                        "off needs a second person.",
                group = GROUP_APPROVALS,
                guardedSwitch = true,
            ),
            TenantSettingDefinition(
                key = BUSINESS_DATE_AUTO_ADVANCE_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "false",
                label = "Advance the business date automatically",
                description =
                    "When true, the platform advances an open business date one day at a time " +
                        "until it reaches the organisation's local date, without a manual " +
                        "request, once the platform operator has switched scheduled advances " +
                        "on. Switching it on needs business_date.advance.",
                group = GROUP_BUSINESS_DATE,
            ),
            TenantSettingDefinition(
                key = AUDIT_RETENTION_DAYS_KEY,
                valueType = TenantSettingValueType.INT,
                sensitive = false,
                platformAdminOnly = true,
                defaultValue = null,
                label = "Audit retention (days)",
                description =
                    "How many days audit events are kept. Unset keeps them for good. Once the " +
                        "platform operator turns the retention job on, routine successful " +
                        "events older than this are deleted; refused, failed and high-severity " +
                        "events are kept. At least 2555 days (seven years). Platform " +
                        "administrators only.",
                group = GROUP_AUDIT,
                minimum = AUDIT_RETENTION_MINIMUM_DAYS,
                maximum = AUDIT_RETENTION_MAXIMUM_DAYS,
            ),
            TenantSettingDefinition(
                key = MEMBER_NUMBER_PREFIX_KEY,
                valueType = TenantSettingValueType.STRING,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Member number prefix",
                description =
                    "Up to six capital letters, digits, '/' or '-' written before every new " +
                        "member number. Unset, there is none. Existing numbers do not change.",
                group = GROUP_MEMBERS,
                pattern = Regex("[A-Z0-9/-]{1,6}"),
            ),
            TenantSettingDefinition(
                key = MEMBER_NUMBER_PADDING_KEY,
                valueType = TenantSettingValueType.INT,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "6",
                label = "Member number digits",
                description =
                    "New member numbers are padded with zeros to this many digits, from 1 to 12.",
                group = GROUP_MEMBERS,
                minimum = 1,
                maximum = MEMBER_NUMBER_PADDING_MAXIMUM,
            ),
            TenantSettingDefinition(
                key = MEMBER_NUMBER_BRANCH_CODE_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "false",
                label = "Include the branch code in member numbers",
                description =
                    "When on, a new member number carries the code of the member's home branch " +
                        "and a hyphen before the digits.",
                group = GROUP_MEMBERS,
            ),
            TenantSettingDefinition(
                key = MEMBER_CONTACT_CHANGE_NOTICE_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "true",
                label = "Tell the old phone number about a change",
                description =
                    "When on, a member whose phone number is changed is told by SMS at the " +
                        "number they held before.",
                group = GROUP_MEMBERS,
            ),
            TenantSettingDefinition(
                key = MEMBER_EXIT_SIGNED_REQUEST_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "false",
                label = "Require a signed request to leave",
                description =
                    "When on, a voluntary exit is completed only once the member's signed " +
                        "request is attached.",
                group = GROUP_MEMBERS,
            ),
            TenantSettingDefinition(
                key = MEMBER_RETENTION_YEARS_KEY,
                valueType = TenantSettingValueType.INT,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Former member data retention (years)",
                description =
                    "How many years after a member leaves their personal data is kept before an " +
                        "approved erasure may remove it, at least seven. Unset, a former " +
                        "member cannot be erased.",
                group = GROUP_MEMBERS,
                minimum = MEMBER_RETENTION_MINIMUM_YEARS,
                maximum = MEMBER_RETENTION_MAXIMUM_YEARS,
            ),
            TenantSettingDefinition(
                key = MEMBER_FEE_MAPPING_SET_KEY,
                valueType = TenantSettingValueType.STRING,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Entrance fee mapping set",
                description =
                    "The id of the approved account mapping set the MEMBER_ENTRANCE_FEE posting " +
                        "rule resolves its account roles with. Unset, only a rule with fixed " +
                        "accounts can post the fee.",
                group = GROUP_MEMBERS,
                pattern = Regex(UUID_PATTERN),
            ),
            consentWording(
                CONSENT_WORDING_PROCESSING_KEY,
                "Consent wording: processing",
                "holding and processing their data",
                GROUP_MEMBERS,
            ),
            consentWording(
                CONSENT_WORDING_MARKETING_KEY,
                "Consent wording: marketing",
                "marketing messages",
                GROUP_MEMBERS,
            ),
            consentWording(
                CONSENT_WORDING_CREDIT_BUREAU_KEY,
                "Consent wording: credit bureau",
                "sharing their data with a credit reference bureau",
                GROUP_MEMBERS,
            ),
            TenantSettingDefinition(
                key = PAYMENTS_MAPPING_SET_KEY,
                valueType = TenantSettingValueType.STRING,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Payments mapping set",
                description =
                    "The id of the approved account mapping set the posting rules of tills and " +
                        "of money held for members resolve their account roles with. Unset, " +
                        "cash cannot be moved.",
                group = GROUP_PAYMENTS,
                pattern = Regex(UUID_PATTERN),
            ),
            TenantSettingDefinition(
                key = CASH_DENOMINATIONS_KEY,
                valueType = TenantSettingValueType.STRING,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Notes and coins",
                description =
                    "The notes and coins a till is counted in, separated by commas, such as " +
                        "1000,500,200,100,50. Unset, any value of the currency is accepted.",
                group = GROUP_PAYMENTS,
                pattern = Regex(DENOMINATIONS_PATTERN),
            ),
            TenantSettingDefinition(
                key = PAYMENTS_THROUGH_RECEIPTS_KEY,
                valueType = TenantSettingValueType.BOOLEAN,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = "false",
                label = "Payments through receipts only",
                description =
                    "When on, shares and the entrance fee are paid through receipts only. It is " +
                        "refused until every product takes its money from the receipts clearing " +
                        "account, and cannot be turned off again.",
                group = GROUP_PAYMENTS,
            ),
        )

    /** All setting definitions in declaration order. */
    val definitions: List<TenantSettingDefinition> get() = definitions0

    private val byKey = definitions0.associateBy(TenantSettingDefinition::key)

    /** Returns the definition for [key], or null when the key is not in the catalog. */
    fun definition(key: String): TenantSettingDefinition? = byKey[key]

    /** Returns the definition for [key]; throws [InvalidOperationException] when unknown. */
    fun require(key: String): TenantSettingDefinition =
        byKey[key]
            ?: throw InvalidOperationException(safeDetail = "Unknown tenant setting key: $key")

    /** Returns every catalog key. */
    fun keys(): Set<String> = byKey.keys

    /**
     * Rows the platform writes for its own bookkeeping, never as tenant settings. Reads treat them
     * as keys that do not exist, so the catalogue is the whole of what a tenant sees.
     */
    val internalKeys: Set<String> = setOf("settings.operational")

    /**
     * Validates [rawValue] for [key] and returns the canonical stored string form. Throws
     * [InvalidOperationException] for an unknown key or a value that fails its type rule. A caller
     * that resolved [definition] itself, a declared switch included, passes it.
     */
    fun canonicalize(
        key: String,
        rawValue: String,
        definition: TenantSettingDefinition = require(key),
    ): String {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            throw InvalidOperationException()
        }
        return when (definition.valueType) {
            TenantSettingValueType.STRING -> definition.requirePattern(trimmed)
            TenantSettingValueType.BOOLEAN -> canonicalizeBoolean(key, trimmed)
            TenantSettingValueType.INT -> canonicalizeInt(definition, trimmed)
            TenantSettingValueType.TIMEZONE -> canonicalizeTimezone(key, trimmed)
            TenantSettingValueType.CURRENCY -> canonicalizeCurrency(trimmed)
        }
    }

    private fun canonicalizeBoolean(
        key: String,
        value: String,
    ): String =
        when (value.lowercase()) {
            "true" -> "true"

            "false" -> "false"

            else -> throw InvalidOperationException(
                safeDetail = "Setting $key must be true or false.",
            )
        }

    private fun canonicalizeInt(
        definition: TenantSettingDefinition,
        value: String,
    ): String {
        val key = definition.key
        val parsed = value.toIntOrNull()
        if (parsed == null || parsed < 0) {
            throw InvalidOperationException(
                safeDetail = "Setting $key must be a non-negative integer.",
            )
        }
        val minimum = definition.minimum ?: 0
        val maximum = definition.maximum ?: Int.MAX_VALUE
        if (parsed !in minimum..maximum) {
            throw InvalidOperationException(
                safeDetail = "Setting $key must be an integer from $minimum to $maximum.",
            )
        }
        return parsed.toString()
    }

    // The same rule the organisation and its branches apply (#276), so the setting can hold any
    // zone a branch may be created with.
    private fun canonicalizeTimezone(
        key: String,
        value: String,
    ): String = TimeZoneRule.require(value, "Setting $key must be a valid IANA time-zone id.")

    /**
     * Canonicalizes a currency setting by asking the ledger, which is the only currency authority.
     *
     * This previously checked membership of `Currency.getAvailableCurrencies()` itself. That was a
     * second reading of the same JDK table, and it accepted codes with no minor unit - `XXX` and
     * the metals - which no amount can be settled in, so a tenant could be left with a base
     * currency it could never post in. [MoneyPolicy.requireSettlementCurrency] answers both
     * questions at once and throws `accounting.currency_invalid`, the same code a posting would
     * report for the same string, rather than the catalog's generic `invalid_operation`.
     */
    private fun canonicalizeCurrency(value: String): String =
        MoneyPolicy.requireSettlementCurrency(value.uppercase()).currencyCode
}
