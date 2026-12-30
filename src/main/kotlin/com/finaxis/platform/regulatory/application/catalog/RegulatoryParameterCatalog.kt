package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDefinition.Companion.KEY_PATTERN
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType

/** A parameter as proposed, before the catalogue judges it (#506, ADR 0060 D5). */
data class ProposedParameter(
    /** The catalogue key the parameter is proposed under. */
    val parameterKey: String,
    /** The storage type the proposer declares, or null to take the catalogue's type. */
    val valueType: RegulatoryParameterValueType?,
    /** The JSON text of the value. */
    val valueJson: String,
    /** The source citation of the value. */
    val sourceCitation: String,
)

/** A parameter the catalogue accepted, holding its canonical JSON text (#506). */
data class ValidatedParameter(
    /** The catalogue key. */
    val parameterKey: String,
    /** The storage type, the catalogue's own. */
    val valueType: RegulatoryParameterValueType,
    /** The value in canonical JSON text, as it is stored. */
    val canonicalValueJson: String,
    /** The source citation, as it was proposed. */
    val sourceCitation: String,
)

/**
 * The outcome of checking one [ProposedParameter]: [parameter] is set exactly when [violations] is
 * empty.
 */
data class ParameterCheck(
    /** The accepted parameter, or null when it was refused. */
    val parameter: ValidatedParameter?,
    /** Every refusal found, in the order the rules judge them. */
    val violations: List<ParameterViolation>,
)

/**
 * The closed, typed set of regulatory parameters (#506, ADR 0060 D5 to D7 and Q3), like
 * `TenantSettingCatalog`: a key is known only if it is defined here, and each defines its storage
 * type, unit, owning epic, citation forms and bounds. [check] judges one parameter; a version's
 * set is judged by `checkVersion`. Nothing in production calls it yet (#509).
 */
object RegulatoryParameterCatalog {
    /** The ISO 639-1 codes of the languages a tenant may support, as a list. */
    const val SUPPORTED_LANGUAGES = "supported_languages"

    /** The ISO 639-1 code of the language a tenant defaults to. */
    const val DEFAULT_LANGUAGE = "default_language"

    /** The ISO 4217 code of the market's currency, the currency of every money value. */
    const val MARKET_CURRENCY = "market_currency"

    /** The IANA time zone of the market. */
    const val MARKET_TIMEZONE = "market_timezone"

    /** The identity documents a member may register with, any one of them (ADR 0062 P3). */
    const val MEMBER_IDENTITY_DOCUMENT = "member_identity_document"

    /** The day and month a financial year starts. */
    const val FINANCIAL_YEAR_START = "financial_year_start"

    /** The minimum core capital, as a money amount in the market currency. */
    const val MIN_CORE_CAPITAL_AMOUNT = "min_core_capital_amount"

    /** The minimum core capital as a percentage of total assets. */
    const val MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT = "min_core_capital_to_total_assets_pct"

    /** The minimum institutional capital as a percentage of total assets. */
    const val MIN_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT =
        "min_institutional_capital_to_total_assets_pct"

    /** The minimum net institutional capital as a percentage of total assets. */
    const val MIN_NET_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT =
        "min_net_institutional_capital_to_total_assets_pct"

    /** The minimum core capital as a percentage of deposits. */
    const val MIN_CORE_CAPITAL_TO_DEPOSITS_PCT = "min_core_capital_to_deposits_pct"

    /** The minimum share of core capital held as retained earnings and reserves. */
    const val MIN_RETAINED_AND_RESERVES_SHARE_OF_CORE_CAPITAL_PCT =
        "min_retained_and_reserves_share_of_core_capital_pct"

    /** The minimum liquidity ratio as a percentage. */
    const val MIN_LIQUIDITY_RATIO_PCT = "min_liquidity_ratio_pct"

    /** The maximum external borrowing as a percentage of total assets. */
    const val MAX_EXTERNAL_BORROWING_TO_TOTAL_ASSETS_PCT =
        "max_external_borrowing_to_total_assets_pct"

    /**
     * Whether the pack makes tenant authority limits (`authority_limit`, W5) mandatory; the go-live
     * checklist reads it (ADR 0060 D10).
     */
    const val AUTHORITY_LIMITS_REQUIRED = "authority_limits_required"

    /** How a date on a non-business day moves. */
    const val BUSINESS_DAY_CONVENTION = "business_day_convention"

    /** The days of the week that are non-business days. */
    const val WEEKEND_DAYS = "weekend_days"

    /** The classification schemes every postable account must carry (ADR 0061 A5). */
    const val REQUIRED_CLASSIFICATION_SCHEMES = "required_classification_schemes"

    /**
     * The minimum share of a year's surplus that an appropriation transfers to the statutory
     * reserve, as a percentage (#524, ADR 0061 D11, A9).
     */
    const val RESERVE_TRANSFER_MIN_OF_SURPLUS = "reserve_transfer_min_of_surplus"

    /** The source that verifies a member's identity; `MANUAL` when absent (ADR 0062 P3). */
    const val IDENTITY_VERIFICATION_SOURCE = "identity_verification_source"

    /** Whether an individual member must give a tax number to submit (ADR 0062 P3). */
    const val MEMBER_TAX_IDENTIFIER_REQUIRED = "member_tax_identifier_required"

    /** The documents an individual member's application must hold (ADR 0062 P3). */
    const val INDIVIDUAL_REQUIRED_DOCUMENTS = "individual_required_documents"

    /** The documents a group or company member's application must hold (ADR 0062 P3). */
    const val ENTITY_REQUIRED_DOCUMENTS = "entity_required_documents"

    /**
     * The identifiers a group or company member must give to submit (ADR 0062 P3). A joint member
     * needs neither a registration number nor a tax number (owner decision).
     */
    const val ENTITY_REQUIRED_IDENTIFIERS = "entity_required_identifiers"

    /** The months between reviews of a member's KYC; no due dates when absent (ADR 0062 P3). */
    const val KYC_REFRESH_MONTHS = "kyc_refresh_months"

    /** The days to answer a data-subject request; the officer sets the date when absent. */
    const val DATA_SUBJECT_RESPONSE_DAYS = "data_subject_response_days"

    /** The most days a by-law may make a voluntary exit wait (ADR 0062 P13). */
    const val MAX_EXIT_NOTICE_DAYS = "max_exit_notice_days"

    /** The fewest months a by-law may set before a member is dormant (ADR 0062 P13). */
    const val MIN_DORMANCY_MONTHS = "min_dormancy_months"

    /** Whether a member's shares may be refunded at all (ADR 0064 S1). */
    const val SHARE_REFUND_ALLOWED = "share_refund_allowed"

    /** Whether compulsory shares may be set off against a member's debt (ADR 0064 S5). */
    const val COMPULSORY_SHARES_SEIZABLE = "compulsory_shares_seizable"

    /** Whether raising a share's par value or minimum needs the regulator (ADR 0064 S3). */
    const val SHARE_TERMS_INCREASE_REQUIRES_APPROVAL = "share_terms_increase_requires_approval"

    /** The most of a society's share capital one member may hold (ADR 0064 S2). */
    const val MAX_SHARE_OWNERSHIP_PERCENT = "max_share_ownership_percent"

    /** Whether a member may transfer shares to another (ADR 0064 S20). */
    const val SHARE_TRANSFER_ALLOWED = "share_transfer_allowed"

    /** The months shares are held before they are transferred (ADR 0064 S20). */
    const val SHARE_TRANSFER_MIN_HOLDING_MONTHS = "share_transfer_min_holding_months"

    /** The days of notice before shares pay a loan (ADR 0064 S5). */
    const val SHARE_OFFSET_NOTICE_DAYS = "share_offset_notice_days"

    /** The bases a dividend may be worked out on (ADR 0064 S6). */
    const val DIVIDEND_ALLOWED_BASES = "dividend_allowed_bases"

    /** The share of the minimum share capital due at admission (ADR 0064 S8). */
    const val SHARE_BUILDUP_INITIAL_PERCENT = "share_buildup_initial_percent"

    /** The most months the by-laws may give a member to pay the minimum in full (ADR 0064 S8). */
    const val SHARE_BUILDUP_MONTHS = "share_buildup_months"

    /** Whether a dividend needs the regulator's approval (ADR 0064 S6). */
    const val DIVIDEND_REQUIRES_REGULATOR_APPROVAL = "dividend_requires_regulator_approval"

    /** The tax withheld from a dividend (ADR 0064 S21). */
    const val DIVIDEND_WITHHOLDING_TAX_PERCENT = "dividend_withholding_tax_percent"

    /** The business days to explain money that does not match (ADR 0067 M8). */
    const val RECONCILIATION_RESOLVE_DAYS = "reconciliation_resolve_days"

    /** The business days after which it is escalated (ADR 0067 M8). */
    const val RECONCILIATION_ESCALATE_DAYS = "reconciliation_escalate_days"

    /** The types of deposit product a society may offer (ADR 0068 N1). */
    const val DEPOSIT_PRODUCT_TYPES_ALLOWED = "deposit_product_types_allowed"

    /** Whether a member's savings may move to another member's account (ADR 0068 N8). */
    const val MEMBER_TO_MEMBER_TRANSFER_ALLOWED = "member_to_member_transfer_allowed"

    /** The tax withheld from the interest on deposits (ADR 0068 N5). */
    const val INTEREST_WITHHOLDING_TAX_PERCENT = "interest_withholding_tax_percent"

    /** The months without the member's own activity after which savings are dormant (N10). */
    const val SAVINGS_DORMANCY_MONTHS = "savings_dormancy_months"

    /** The months after which savings nobody claims are presumed unclaimed (ADR 0068 N10). */
    const val UNCLAIMED_AFTER_MONTHS = "unclaimed_after_months"

    /** The same for a fixed deposit that renewed itself, from its first end (ADR 0068 N10). */
    const val UNCLAIMED_AFTER_MONTHS_RENEWING_TERM = "unclaimed_after_months_renewing_term"

    /** Where unclaimed savings go: the authority or the society's reserve (ADR 0068 N10). */
    const val UNCLAIMED_DESTINATION = "unclaimed_destination"

    /** The days of notice before unclaimed savings go there (ADR 0068 N10). */
    const val UNCLAIMED_NOTICE_DAYS = "unclaimed_notice_days"

    /** Whether the general meeting has to agree first (ADR 0068 N10). */
    const val UNCLAIMED_NEEDS_GENERAL_MEETING = "unclaimed_needs_general_meeting"

    /** The days within which a member who leaves gets their deposits back (ADR 0068 N11). */
    const val DEPOSIT_REFUND_MAX_DAYS = "deposit_refund_max_days"

    /** The days of notice before a member's deposits pay their loan (ADR 0068 N11). */
    const val DEPOSIT_OFFSET_NOTICE_DAYS = "deposit_offset_notice_days"

    /** Whether a committee has to approve every loan (ADR 0069 N2). */
    const val LOAN_COMMITTEE_REQUIRED = "loan_committee_required"

    /** The longest term of a loan, in months (ADR 0069 N1). */
    const val LOAN_MAX_TERM_MONTHS = "loan_max_term_months"

    /** Whether paying a loan off early may cost the member a charge (ADR 0069 N1). */
    const val LOAN_PREPAYMENT_CHARGE_ALLOWED = "loan_prepayment_charge_allowed"

    /** How much of a loan has to be secured: `NONE`, `PARTIAL` or `FULL` (ADR 0069 N1). */
    const val LOAN_SECURITY_RULE = "loan_security_rule"

    /** Whether a loan product needs the regulator's approval (ADR 0069 N1). */
    const val LOAN_PRODUCT_NEEDS_AUTHORITY = "loan_product_needs_authority"

    /**
     * Whether the interest on a delinquent loan is capped at what was owed when it became
     * delinquent (ADR 0069 N7).
     */
    const val DELINQUENT_INTEREST_CAPPED = "delinquent_interest_capped"

    /** The days in arrears after which a loan is delinquent (ADR 0069 N7). */
    const val LOAN_DELINQUENT_AFTER_DAYS = "loan_delinquent_after_days"

    /** What a loan application has to state (ADR 0069 N4). */
    const val LOAN_APPLICATION_REQUIRED_FIELDS = "loan_application_required_fields"

    /** The days within which a loan application has to be decided (ADR 0069 N4). */
    const val LOAN_DECISION_DAYS = "loan_decision_days"

    /** Whether a member who is behind with a loan gets no other (ADR 0069 N5). */
    const val LOAN_REFUSED_WHILE_IN_DEFAULT = "loan_refused_while_in_default"

    /** The most one member owes, in percent of core capital, when secured (ADR 0069 N5). */
    const val SINGLE_BORROWER_SECURED_PERCENT = "single_borrower_secured_percent"

    /** The most one member owes, in percent of core capital, otherwise (ADR 0069 N5). */
    const val SINGLE_BORROWER_OTHER_PERCENT = "single_borrower_other_percent"

    /** The definitions of the v1 catalogue, in the order of the ERD's table. */
    val definitions: List<RegulatoryParameterDefinition> = RegulatoryParameterEntries.all

    private val byKey: Map<String, RegulatoryParameterDefinition> =
        definitions.associateBy { it.key }

    /** The definition of [key], or null when the catalogue does not define it. */
    fun definition(key: String): RegulatoryParameterDefinition? = byKey[key]

    /** Every key the catalogue defines. */
    fun keys(): Set<String> = byKey.keys

    /**
     * Judges one [parameter]. An unknown key, or a declared type that is not the catalogue's,
     * stops the check. Otherwise the citation and the value are both judged and every refusal is
     * reported; the parameter is returned only when nothing is refused. No detail names a
     * submitted value or an unknown submitted key (#506 decision J).
     */
    fun check(parameter: ProposedParameter): ParameterCheck {
        val definition =
            byKey[parameter.parameterKey]
                ?: return ParameterCheck(null, listOf(unknownKey(parameter.parameterKey)))
        val declared = parameter.valueType
        if (declared != null && declared != definition.valueType) {
            return ParameterCheck(null, listOf(typeMismatch(definition)))
        }
        val citation =
            CitationRule.check(
                definition.key,
                parameter.sourceCitation,
                definition.citationForms,
            )
        return when (val value = judgeValue(definition, parameter.valueJson)) {
            is ValueCheck.Accepted -> {
                if (citation == null) {
                    accepted(definition, parameter, value.canonicalJson)
                } else {
                    ParameterCheck(null, listOf(citation))
                }
            }

            is ValueCheck.Refused -> {
                val refusal = ParameterViolation(definition.key, value.code, value.detail)
                ParameterCheck(null, listOfNotNull(citation, refusal))
            }
        }
    }

    /**
     * Checks a whole version's [parameters] for [licenceClass] (#506, ADR 0060 D5 and W1): every
     * parameter is judged by [check], then the set is judged for a key given twice, a key the class
     * requires and absent, and the cross-key rules. The result's parameters are empty whenever it
     * holds a violation; the violations are sorted by key (null first), then code, then detail, so
     * the same input in any order gives the same result. An unknown licence class requires only the
     * keys every known class requires. The size of the submitted list is bounded by the caller's
     * request DTO; each value is already capped by CanonicalJson's length limit.
     */
    fun checkVersion(
        licenceClass: String,
        parameters: List<ProposedParameter>,
    ): VersionCheck = ParameterSetRules.check(licenceClass, parameters, definitions, ::check)

    private fun accepted(
        definition: RegulatoryParameterDefinition,
        parameter: ProposedParameter,
        canonicalJson: String,
    ): ParameterCheck =
        ParameterCheck(
            ValidatedParameter(
                parameterKey = definition.key,
                valueType = definition.valueType,
                canonicalValueJson = canonicalJson,
                sourceCitation = parameter.sourceCitation,
            ),
            emptyList(),
        )

    private fun judgeValue(
        definition: RegulatoryParameterDefinition,
        valueJson: String,
    ): ValueCheck {
        val node =
            CanonicalJson.parseOrNull(valueJson)
                ?: return ValueCheck.Refused(
                    RegulatoryParameterErrors.VALUE_INVALID,
                    "${definition.key} must be a well-formed JSON value of at most " +
                        "${CanonicalJson.MAXIMUM_LENGTH} characters.",
                )
        return ParameterValueRules.check(definition, node)
    }

    /** The key is named only when it has the key shape; a longer or odd text is not echoed. */
    private fun unknownKey(submitted: String): ParameterViolation =
        ParameterViolation(
            parameterKey = submitted.takeIf { KEY_PATTERN.matches(it) },
            code = RegulatoryParameterErrors.KEY_UNKNOWN,
            detail = "Unknown regulatory parameter key.",
        )

    private fun typeMismatch(definition: RegulatoryParameterDefinition): ParameterViolation =
        ParameterViolation(
            parameterKey = definition.key,
            code = RegulatoryParameterErrors.VALUE_TYPE_MISMATCH,
            detail =
                "The catalogue's type for parameter ${definition.key} is " +
                    "${definition.valueType.name}.",
        )
}
