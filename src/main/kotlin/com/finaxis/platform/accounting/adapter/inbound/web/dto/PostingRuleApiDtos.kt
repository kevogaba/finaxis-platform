package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunProblem
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunResult
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionPreview
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidRequestException
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Optional
import java.util.UUID

/** The longest rule or event name a request may carry. */
const val POSTING_RULE_NAME_MAX_LENGTH = 200

/** The longest rule or version description a request may carry. */
const val POSTING_RULE_DESCRIPTION_MAX_LENGTH = 1000

/** The most legs a version may carry. */
const val POSTING_RULE_MAX_LEGS = 50

/** The most facts one submission, preview or dry run may carry. */
const val POSTING_RULE_MAX_FACTS = 50

/** `chk_posting_rule_leg_narrative`: a leg's narrative is at most 200 characters. */
const val POSTING_RULE_LEG_NARRATIVE_MAX_LENGTH = 200

/** `chk_posting_rule_code`. */
private const val RULE_CODE_PATTERN = "^[A-Za-z0-9._-]{1,64}$"

/** `chk_posting_rule_event_code`, and `chk_posting_rule_leg_amount_source` for a fact code. */
private const val EVENT_CODE_PATTERN = "^[A-Z][A-Z0-9_]{0,63}$"

/** `chk_posting_rule_product_class`. */
private const val PRODUCT_CLASS_PATTERN = "^[A-Z][A-Z0-9_:.-]{0,63}$"

/** `chk_posting_rule_currency`. */
private const val CURRENCY_PATTERN = "^[A-Z]{3}$"

/** `NUMERIC(23, 6)`: at most 17 integer and 6 fractional digits. */
private const val AMOUNT_PATTERN = "^-?\\d{1,17}(\\.\\d{1,6})?$"

/**
 * `NUMERIC(20, 10)` and positive, as `LegConversionPolicy.requireRate` reads it: at most 10
 * significant integer and 10 fractional digits once leading and trailing zeros are set aside, at
 * least one of them non-zero. So `"129.500000000000"` and `"0001.5"` are accepted as the domain
 * accepts them, and whatever this accepts the domain accepts.
 */
private const val RATE_PATTERN = "^(?=.*[1-9])0*\\d{1,10}(\\.\\d{1,10}0*)?$"

/** `NUMERIC(9, 6)`: at most 3 integer and 6 fractional digits. */
private const val PERCENTAGE_PATTERN = "^\\d{1,3}(\\.\\d{1,6})?$"

private const val SUBLEDGER_REFERENCE_MAX_LENGTH = 200

/** What a rule answers: an event and two optional dimensions. */
data class PostingRuleSelectorRequest(
    @field:NotBlank
    @field:Pattern(regexp = EVENT_CODE_PATTERN)
    @field:Schema(example = "SAVINGS_DEPOSIT")
    val eventCode: String? = null,
    @field:Pattern(regexp = PRODUCT_CLASS_PATTERN)
    @field:Schema(example = "SAVINGS:REGULAR", nullable = true)
    val productClass: String? = null,
    @field:Pattern(regexp = CURRENCY_PATTERN)
    @field:Schema(example = "KES", nullable = true)
    val currencyCode: String? = null,
)

/** Request payload for adding a rule. A rule has no versions and no status of its own. */
data class CreatePostingRuleRequest(
    @field:NotBlank
    @field:Pattern(regexp = RULE_CODE_PATTERN)
    @field:Schema(example = "SAVINGS-DEPOSIT")
    val code: String? = null,
    @field:NotBlank
    @field:Size(max = POSTING_RULE_NAME_MAX_LENGTH)
    val name: String? = null,
    @field:Size(max = POSTING_RULE_DESCRIPTION_MAX_LENGTH)
    val description: String? = null,
    @field:NotNull
    @field:Valid
    val selector: PostingRuleSelectorRequest? = null,
)

/**
 * One leg of a version. Legs are numbered by their position in the list, from 1, so a body can
 * never carry a gap or a duplicate. [amountPercentage] is a plain decimal string in (0, 100] and
 * defaults to `100`; a residual leg's own percentage is never applied.
 *
 * A leg names **exactly one** of [accountId] (a fixed account) and [accountRole] (an account role
 * the posting's mapping set resolves, ADR 0061 D2); the service refuses both or neither.
 *
 * A **rounding leg** (ADR 0057 decision 9) sets [rounding] and names [accountId], which must be
 * the tenant's `FX_ROUNDING` account; it carries no [side], [amountSource], [amountPercentage] or
 * [isResidual], because the engine derives its side and amount. Every other leg needs [side] and
 * [amountSource].
 */
data class PostingRuleLegRequest(
    @field:Schema(nullable = true, description = "Required unless rounding.")
    val side: PostingSide? = null,
    @field:Schema(
        nullable = true,
        description = "A fixed account. Exactly one of account_id and account_role is required.",
    )
    val accountId: UUID? = null,
    @field:Pattern(regexp = EVENT_CODE_PATTERN)
    @field:Schema(
        example = "PRINCIPAL",
        nullable = true,
        description = "Required unless rounding.",
    )
    val amountSource: String? = null,
    @field:Pattern(regexp = PERCENTAGE_PATTERN)
    @field:Schema(type = "string", example = "100", defaultValue = "100")
    val amountPercentage: String? = null,
    val isResidual: Boolean = false,
    @field:Size(max = POSTING_RULE_LEG_NARRATIVE_MAX_LENGTH)
    val narrative: String? = null,
    @field:Schema(
        defaultValue = "false",
        description =
            "The exchange's rounding leg: no side, amount_source, amount_percentage or " +
                "is_residual; account_id is the tenant's FX_ROUNDING account.",
    )
    val rounding: Boolean = false,
    @field:Schema(
        defaultValue = "false",
        description =
            "The leg settles a foreign monetary balance: the engine restates it at the " +
                "position's carrying value at posting and books the realised gain or loss to " +
                "the FX_REALISED account (ADR 0058). Not on a rounding leg.",
    )
    val settlesAtCarrying: Boolean = false,
    @field:Schema(
        nullable = true,
        description =
            "An account role, resolved through the posting's mapping set (ADR 0061). Exactly one " +
                "of account_id and account_role is required; a rounding leg takes account_id only.",
    )
    val accountRole: AccountRole? = null,
)

/** Request payload for the next `DRAFT` version of a rule. */
data class CreatePostingRuleVersionRequest(
    @field:NotNull
    @field:Schema(example = "01-01-2027", description = "dd-MM-yyyy")
    val effectiveFrom: LocalDate? = null,
    @field:Size(max = POSTING_RULE_DESCRIPTION_MAX_LENGTH)
    val description: String? = null,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:NotEmpty
    @field:Size(max = POSTING_RULE_MAX_LEGS)
    val legs: List<@Valid PostingRuleLegRequest>? = null,
)

/**
 * Request payload for amending a `DRAFT` version. Every field but [rowVersion] is optional and an
 * absent field is left unchanged; supplying [legs] replaces the whole leg set. `description`
 * tells absent from an explicit JSON `null`, which clears it ([Optional] is the carrier). An
 * explicit `null` for any other field is a 400, never a silent "keep".
 */
data class AmendPostingRuleVersionRequest(
    @field:NotNull
    @field:PositiveOrZero
    @field:Schema(description = "The version's row_version as the maker read it.")
    val rowVersion: Long? = null,
    @param:JsonSetter(nulls = Nulls.FAIL)
    @field:Schema(example = "01-01-2027", description = "dd-MM-yyyy")
    val effectiveFrom: LocalDate? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        description = "Absent leaves the description alone; an explicit null clears it.",
    )
    val description: Optional<String>? = null,
    @param:JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    @field:Size(min = 1, max = POSTING_RULE_MAX_LEGS)
    val legs: List<@Valid PostingRuleLegRequest>? = null,
) {
    /** True when the body names nothing to amend besides [rowVersion]. */
    fun isEmpty(): Boolean = effectiveFrom == null && description == null && legs == null
}

/**
 * Request payload of a posting-rule version act. The reason is optional on the wire because the
 * service owns which acts require one, records a missing one as a `DENIED` audit row (#389) and
 * bounds its length.
 */
data class PostingRuleTransitionRequest(
    val reason: String? = null,
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

/** Request payload of a retirement: the reason and the last date the version governs. */
data class RetirePostingRuleVersionRequest(
    val reason: String? = null,
    @field:Schema(
        example = "31-12-2027",
        description = "dd-MM-yyyy. Required; a retirement without it is refused by the service.",
    )
    val effectiveTo: LocalDate? = null,
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

/**
 * One financial fact: an amount, denominated in a currency, optionally naming its position.
 * [functionalPerUnitRate] is the declared rate (ADR 0050 decisions 3 and 4), functional units per
 * one unit of [currencyCode], required for a currency other than the tenant's functional one; a
 * fact that omits it is refused by the engine with `accounting.exchange_rate_required`.
 */
data class FinancialFactRequest(
    @field:NotBlank
    @field:Pattern(regexp = EVENT_CODE_PATTERN)
    @field:Schema(example = "PRINCIPAL")
    val code: String? = null,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(type = "string", example = "1000.00")
    val amount: String? = null,
    @field:NotBlank
    @field:Pattern(regexp = CURRENCY_PATTERN)
    @field:Schema(example = "KES")
    val currencyCode: String? = null,
    @field:Size(max = SUBLEDGER_REFERENCE_MAX_LENGTH)
    val positionReference: String? = null,
    @field:Pattern(regexp = RATE_PATTERN)
    @field:Schema(
        type = "string",
        nullable = true,
        example = "129.5",
        description =
            "Functional units per one unit of currency_code: positive, at most 10 integer and " +
                "10 fractional digits. Required outside the functional currency.",
    )
    val functionalPerUnitRate: String? = null,
    @field:Schema(
        nullable = true,
        description =
            "The branch the fact belongs to (V70): absent or the request's own branch is the " +
                "origin. A fact of another branch makes its legs post there, in a journal of " +
                "their own, linked through the tenant's INTER_BRANCH account.",
    )
    val branchId: UUID? = null,
)

/**
 * Request payload of a submission: the sample facts the version's legs are previewed against, and
 * the approved mapping set the version's roles are previewed through (ADR 0061 R4). Without a set
 * a version with role legs is judged for its arithmetic only.
 */
data class SubmitPostingRuleVersionRequest(
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Size(max = POSTING_RULE_MAX_FACTS)
    val previewFacts: List<@Valid FinancialFactRequest>? = null,
    @field:Schema(nullable = true, description = "An approved account mapping set.")
    val mappingSetId: UUID? = null,
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

/** Request payload of a version preview: sample facts, and how a defect is reported. */
data class PreviewPostingRuleVersionRequest(
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:NotEmpty
    @field:Size(max = POSTING_RULE_MAX_FACTS)
    val facts: List<@Valid FinancialFactRequest>? = null,
    @field:Schema(description = "Defaults to REPORT_PROBLEM.")
    val mode: PostingRuleDryRunMode? = null,
    @field:Schema(nullable = true, description = "An approved account mapping set.")
    val mappingSetId: UUID? = null,
)

/** Request payload of a dry run: what a posting of these facts would do on the date. */
data class PostingRuleDryRunRequest(
    @field:NotBlank
    @field:Pattern(regexp = EVENT_CODE_PATTERN)
    val eventCode: String? = null,
    @field:Pattern(regexp = PRODUCT_CLASS_PATTERN)
    val productClass: String? = null,
    @field:NotNull
    @field:Schema(example = "15-01-2027", description = "dd-MM-yyyy")
    val postingDate: LocalDate? = null,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:NotEmpty
    @field:Size(max = POSTING_RULE_MAX_FACTS)
    val facts: List<@Valid FinancialFactRequest>? = null,
    @field:Schema(description = "Defaults to STRICT.")
    val mode: PostingRuleDryRunMode? = null,
    @field:Schema(nullable = true, description = "An approved account mapping set.")
    val mappingSetId: UUID? = null,
)

/** Public representation of a rule's selector. */
data class PostingRuleSelectorResponse(
    val eventCode: String,
    val productClass: String?,
    val currencyCode: String?,
)

/** Public representation of a posting rule. */
data class PostingRuleResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val description: String?,
    val selector: PostingRuleSelectorResponse,
    val rowVersion: Long,
)

/** Public representation of one leg of a version. */
data class PostingRuleLegResponse(
    val legNumber: Int,
    @field:Schema(nullable = true, description = "Null on the rounding leg, whose side is derived.")
    val side: PostingSide?,
    val accountResolution: AccountResolution,
    @field:Schema(nullable = true, description = "Null on a role leg, which names no account.")
    val accountId: UUID?,
    @field:Schema(nullable = true, description = "Null on a fixed-account leg.")
    val accountRole: AccountRole?,
    @field:Schema(nullable = true, description = "Null on the rounding leg, which has no fact.")
    val amountSource: String?,
    @field:Schema(type = "string", example = "100")
    val amountPercentage: String,
    val isResidual: Boolean,
    @field:Schema(description = "The leg the engine derives from the exchange's rounding gap.")
    val isRounding: Boolean,
    @field:Schema(description = "The leg is restated at the carrying value at posting.")
    val settlesAtCarrying: Boolean,
    val narrative: String?,
)

/** A version without its legs, as listings and previews carry it. */
data class PostingRuleVersionSummaryResponse(
    val id: UUID,
    val ruleId: UUID,
    val versionNumber: Int,
    val status: PostingRuleVersionStatus,
    @field:Schema(example = "01-01-2027")
    val effectiveFrom: LocalDate,
    @field:Schema(nullable = true)
    val effectiveTo: LocalDate?,
    val description: String?,
    val statusReason: String?,
    val rowVersion: Long,
)

/** A version with its legs inline. */
data class PostingRuleVersionResponse(
    val id: UUID,
    val ruleId: UUID,
    val versionNumber: Int,
    val status: PostingRuleVersionStatus,
    @field:Schema(example = "01-01-2027")
    val effectiveFrom: LocalDate,
    @field:Schema(nullable = true)
    val effectiveTo: LocalDate?,
    val description: String?,
    val statusReason: String?,
    val rowVersion: Long,
    val legs: List<PostingRuleLegResponse>,
)

/** One ledger leg a dry run or a preview would post. */
data class PostingLegResponse(
    val accountId: UUID,
    val side: PostingSide,
    @field:Schema(type = "string", example = "1000.00")
    val amount: String,
    val currencyCode: String,
    val narrative: String?,
    val subledgerReference: String?,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "129.5",
        description = "Functional units per one unit of currency_code; null when none is declared.",
    )
    val functionalPerUnitRate: String?,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "12950.00",
        description = "The amount in the tenant's functional currency; null when none is declared.",
    )
    val functionalAmount: String?,
    @field:Schema(
        nullable = true,
        description =
            "The branch the leg posts to; null is the request's own branch. A preview or a dry " +
                "run does not show the INTER_BRANCH balancing lines a posting across branches " +
                "adds: the engine writes those, and they are not part of a rule's legs.",
    )
    val branchId: UUID? = null,
)

/** The first defect a lenient dry run or preview found, in the terms a posting would refuse it. */
data class PostingRuleProblemResponse(
    val code: String,
    val detail: String,
)

/** What a posting of the facts would do on the date, and the approved version that answers it. */
data class PostingRuleDryRunResponse(
    val postingRuleVersionId: UUID,
    val legs: List<PostingLegResponse>,
    val problem: PostingRuleProblemResponse?,
)

/** What one named version would post for the facts, with its status and window beside it. */
data class PostingRuleVersionPreviewResponse(
    val version: PostingRuleVersionSummaryResponse,
    val rule: PostingRuleResponse,
    val functionalCurrency: String,
    @field:Schema(
        description =
            "Whether the rule's selector currency matches the currency the previewed facts " +
                "share, or the functional currency when they are mixed or absent (ADR 0050 " +
                "decision 7). It judges that one dimension and is not a reachability verdict.",
    )
    val selectorMatchesFactsCurrency: Boolean,
    val legs: List<PostingLegResponse>,
    val problem: PostingRuleProblemResponse?,
)

/** Projects a rule onto its public representation. */
fun PostingRule.toResponse(): PostingRuleResponse =
    PostingRuleResponse(
        id = id,
        code = code,
        name = name,
        description = description,
        selector = selector.toResponse(),
        rowVersion = rowVersion,
    )

private fun PostingRuleSelector.toResponse() =
    PostingRuleSelectorResponse(eventCode, productClass, currencyCode)

/**
 * Projects a leg onto its public representation. The percentage is a plain decimal string without
 * the trailing zeros `NUMERIC(9, 6)` pads it with (`100`, not `100.000000`).
 */
fun PostingRuleLeg.toResponse(): PostingRuleLegResponse =
    PostingRuleLegResponse(
        legNumber = legNumber,
        side = side,
        accountResolution = accountResolution,
        accountId = fixedAccountId,
        accountRole = role,
        amountSource = amountSource,
        amountPercentage = amountPercentage.stripTrailingZeros().toPlainString(),
        isResidual = isResidual,
        isRounding = isRounding,
        settlesAtCarrying = settlesAtCarrying,
        narrative = narrative,
    )

/** Projects a version, without its legs, onto its public representation. */
fun PostingRuleVersion.toSummaryResponse(): PostingRuleVersionSummaryResponse =
    PostingRuleVersionSummaryResponse(
        id = id,
        ruleId = ruleId,
        versionNumber = versionNumber,
        status = status,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        description = description,
        statusReason = statusReason,
        rowVersion = rowVersion,
    )

/** Projects a version with its [legs] onto its public representation. */
fun PostingRuleVersion.toResponse(legs: List<PostingRuleLeg>): PostingRuleVersionResponse =
    PostingRuleVersionResponse(
        id = id,
        ruleId = ruleId,
        versionNumber = versionNumber,
        status = status,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        description = description,
        statusReason = statusReason,
        rowVersion = rowVersion,
        legs = legs.map { it.toResponse() },
    )

/** Projects a ledger leg; the amount is the plain decimal the resolver produced, unrescaled. */
fun PostingLeg.toResponse(): PostingLegResponse =
    PostingLegResponse(
        accountId = accountId,
        side = side,
        amount = amount.amount.toPlainString(),
        currencyCode = amount.currency,
        narrative = narrative,
        subledgerReference = subledgerReference,
        functionalPerUnitRate = functionalPerUnitRate?.toPlainString(),
        functionalAmount = functionalAmount?.toPlainString(),
        branchId = branchId,
    )

private fun PostingRuleDryRunProblem.toResponse() = PostingRuleProblemResponse(code, detail)

/** Projects a dry-run answer onto its public representation. */
fun PostingRuleDryRunResult.toResponse(): PostingRuleDryRunResponse =
    PostingRuleDryRunResponse(
        postingRuleVersionId = postingRuleVersionId,
        legs = legs.map { it.toResponse() },
        problem = problem?.toResponse(),
    )

/** Projects a preview onto its public representation. */
fun PostingRuleVersionPreview.toResponse(): PostingRuleVersionPreviewResponse =
    PostingRuleVersionPreviewResponse(
        version = version.toSummaryResponse(),
        rule = rule.toResponse(),
        functionalCurrency = functionalCurrency,
        selectorMatchesFactsCurrency = selectorMatchesFactsCurrency,
        legs = legs.map { it.toResponse() },
        problem = problem?.toResponse(),
    )
