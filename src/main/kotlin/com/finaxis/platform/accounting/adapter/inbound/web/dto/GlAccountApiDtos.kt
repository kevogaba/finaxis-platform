package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.NormalBalance
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.toResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.util.Optional
import java.util.UUID

/** The longest account name a request may carry. */
const val GL_ACCOUNT_NAME_MAX_LENGTH = 200

/** The longest account description a request may carry. */
const val GL_ACCOUNT_DESCRIPTION_MAX_LENGTH = 1000

private const val CODE_PATTERN = "^[A-Za-z0-9._-]+\$"

/** The shape of an ISO 4217 currency code; whether the code exists is the service's to decide. */
const val CURRENCY_CODE_PATTERN = "^[A-Z]{3}\$"

/**
 * Request payload for adding an account to the chart. The account always lands in `DRAFT`; the
 * identity of the maker comes from the request context, never from this body.
 */
data class CreateGlAccountRequest(
    @field:NotBlank
    @field:Size(max = AccountCode.MAX_LENGTH)
    @field:Pattern(
        regexp = CODE_PATTERN,
        message = "may contain letters, digits, dots, dashes and underscores only",
    )
    @field:Schema(example = "1010")
    val code: String? = null,
    @field:NotBlank
    @field:Size(max = GL_ACCOUNT_NAME_MAX_LENGTH)
    @field:Schema(example = "Cash at bank")
    val name: String? = null,
    @field:NotNull
    val accountClass: AccountClass? = null,
    @field:NotNull
    val usage: AccountUsage? = null,
    val parentAccountId: UUID? = null,
    @field:Size(max = GL_ACCOUNT_DESCRIPTION_MAX_LENGTH)
    val description: String? = null,
    val isContraAccount: Boolean = false,
    val manualPostingAllowed: Boolean = false,
    val isControlAccount: Boolean = false,
    val controlSubledgerKind: ControlSubledgerKind? = null,
    @field:Pattern(regexp = CURRENCY_CODE_PATTERN, message = "must be three capital letters")
    @field:Schema(
        example = "USD",
        description =
            "ISO 4217 settlement currency of the account. Omitted: the organisation's " +
                "functional currency.",
    )
    val currencyCode: String? = null,
    @field:Schema(
        description =
            "Optional designation (FX_ROUNDING, FX_REVALUATION, FX_REALISED, " +
                "RETAINED_EARNINGS, INTER_BRANCH, STATUTORY_RESERVE, RECEIPTS_CLEARING, " +
                "PAYOUTS_CLEARING, CASH_OVER_SHORT); at most one live account holds each.",
    )
    val designation: GlAccountDesignation? = null,
    @field:Schema(
        description =
            "Whether the account is retranslated at the closing rate each period. Omitted: " +
                "true for an asset or liability, false otherwise. Only an asset or liability " +
                "can be monetary.",
    )
    val isMonetary: Boolean? = null,
    @field:Schema(
        description =
            "Optional balance-watch tag: a postable, non-control asset or liability account " +
                "whose balance should stay near zero. Alerts when it passes the approved " +
                "threshold for its kind.",
    )
    val balanceWatch: BalanceWatchKind? = null,
)

/**
 * Request payload for amending an account.
 *
 * Every field is optional and an absent field is left unchanged. `description`, `parent_account_id`
 * and `control_subledger_kind` tell absent from an explicit JSON `null`, which clears the value
 * (and moves an account to the root of the chart), as does `designation`; `currency_code` has no
 * such value, so an explicit `null` is refused with a 400; for the others `null` is the same as
 * absent. [Optional] is the carrier: a Kotlin `null` is *absent* and an empty [Optional]
 * is the explicit JSON `null`.
 */
data class UpdateGlAccountRequest(
    @field:Size(max = AccountCode.MAX_LENGTH)
    @field:Pattern(
        regexp = CODE_PATTERN,
        message = "may contain letters, digits, dots, dashes and underscores only",
    )
    val code: String? = null,
    @field:Pattern(regexp = "[\\s\\S]*\\S[\\s\\S]*", message = "must not be blank")
    @field:Size(max = GL_ACCOUNT_NAME_MAX_LENGTH)
    val name: String? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        description = "Absent leaves the description alone; an explicit null clears it.",
    )
    val description: Optional<String>? = null,
    val usage: AccountUsage? = null,
    @field:Schema(
        type = "string",
        format = "uuid",
        nullable = true,
        description = "Absent leaves the parent alone; an explicit null moves it to the root.",
    )
    val parentAccountId: Optional<UUID>? = null,
    val manualPostingAllowed: Boolean? = null,
    val isControlAccount: Boolean? = null,
    @field:Schema(
        implementation = ControlSubledgerKind::class,
        nullable = true,
        description = "Absent leaves the kind alone; an explicit null clears it.",
    )
    val controlSubledgerKind: Optional<ControlSubledgerKind>? = null,
    @field:Schema(
        type = "string",
        pattern = CURRENCY_CODE_PATTERN,
        example = "USD",
        description =
            "ISO 4217 settlement currency; absent leaves it alone and null is refused. " +
                "Changes only while the account is a draft.",
    )
    val currencyCode: Optional<String>? = null,
    @field:Schema(
        implementation = GlAccountDesignation::class,
        nullable = true,
        description =
            "Absent leaves the designation alone; an explicit null clears it. Changes only " +
                "while the account is a draft.",
    )
    val designation: Optional<GlAccountDesignation>? = null,
    @field:Schema(
        description =
            "Whether the account is retranslated at the closing rate; absent leaves it alone. " +
                "Changes while the account is a draft, and on an active account until its " +
                "first revaluation.",
    )
    val isMonetary: Boolean? = null,
    @field:Schema(
        description =
            "The balance-watch tag; absent leaves it alone, null removes it. Changes while the " +
                "account is a draft and on an active account.",
    )
    val balanceWatch: Optional<BalanceWatchKind>? = null,
) {
    /**
     * The description as a [Patch]: absent is [Patch.Unchanged], and an explicit null or a blank
     * value clears it ([Patch.Set] of null), because a blank description is no description.
     */
    fun descriptionPatch(): Patch<String?> =
        when (val patch = description.toPatch()) {
            is Patch.Set -> Patch.Set(patch.value.blankToNull())
            Patch.Unchanged -> Patch.Unchanged
        }

    /** True when the body names no field at all, so there is nothing to amend. */
    fun isEmpty(): Boolean =
        listOf(
            code,
            name,
            description,
            usage,
            parentAccountId,
            manualPostingAllowed,
            isControlAccount,
            controlSubledgerKind,
            currencyCode,
            designation,
            isMonetary,
            balanceWatch,
        ).all { it == null }
}

/**
 * Request payload of a lifecycle act. The reason is optional on the wire because the service owns
 * which acts require one, records a missing one as a `DENIED` audit row (#389) and bounds its
 * length (required or not: any reason over `AccountingControls.MAX_REASON_LENGTH` is refused
 * `DENIED` too), so the body carries no constraint that would answer first or differently.
 */
data class GlAccountTransitionRequest(
    @field:Schema(example = "Branch closed")
    val reason: String? = null,
)

/** Public representation of one chart-of-accounts entry. */
data class GlAccountResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val accountClass: AccountClass,
    val usage: AccountUsage,
    val status: GlAccountStatus,
    val normalBalance: NormalBalance,
    val parentAccountId: UUID?,
    val description: String?,
    val isContraAccount: Boolean,
    val manualPostingAllowed: Boolean,
    val isControlAccount: Boolean,
    val controlSubledgerKind: ControlSubledgerKind?,
    val currencyCode: String,
    val designation: GlAccountDesignation?,
    val isMonetary: Boolean,
    val balanceWatch: BalanceWatchKind?,
    val statusReason: String?,
    val rowVersion: Long,
    @field:Schema(description = CREATED_BY)
    val createdBy: ActorRefResponse?,
    @field:Schema(description = SUBMITTED_BY)
    val submittedBy: ActorRefResponse?,
    @field:Schema(description = APPROVED_BY)
    val approvedBy: ActorRefResponse?,
)

/** The ancestors of an account, root first. Bounded by the chart's maximum depth. */
data class GlAccountAncestryResponse(
    val items: List<GlAccountResponse>,
)

/** Projects the domain account and the people behind it onto its public representation. */
fun GlAccount.toResponse(actors: RecordActors?): GlAccountResponse =
    GlAccountResponse(
        id = id,
        code = code.value,
        name = name,
        accountClass = accountClass,
        usage = usage,
        status = status,
        normalBalance = normalBalance,
        parentAccountId = parentAccountId,
        description = description,
        isContraAccount = isContraAccount,
        manualPostingAllowed = manualPostingAllowed,
        isControlAccount = isControlAccount,
        controlSubledgerKind = controlSubledgerKind,
        currencyCode = currencyCode,
        designation = designation,
        isMonetary = isMonetary,
        balanceWatch = balanceWatch,
        statusReason = statusReason,
        rowVersion = rowVersion,
        createdBy = actors?.createdBy.toResponse(),
        submittedBy = actors?.submittedBy.toResponse(),
        approvedBy = actors?.approvedBy.toResponse(),
    )

/** A blank string is no value: the null the store and the audit rows treat as absent. */
fun String?.blankToNull(): String? = this?.takeIf { it.isNotBlank() }

/**
 * Maps an optional-of-nullable request field onto the application's [Patch]: a Kotlin `null` is
 * an absent field and an empty [Optional] is an explicit JSON `null`.
 */
fun <T : Any> Optional<T>?.toPatch(): Patch<T?> =
    if (this == null) Patch.Unchanged else Patch.Set(orElse(null))
