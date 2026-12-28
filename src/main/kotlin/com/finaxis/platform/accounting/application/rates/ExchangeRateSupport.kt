package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity

/**
 * Writes the success row of a reference-rate or tolerance act (#444), in the act's transaction:
 * `record`, not `recordIndependently`, so a rolled-back act leaves no row claiming it happened.
 * The row is built by [AccountingAuditCommands.success], so it holds identifiers, enumerations,
 * dates and lengths only: never a rate, a band or a reason (#366, ADR 0054 decision 7).
 */
internal fun AuditService.recordSuccess(
    attempt: ControlAttempt,
    severity: AuditSeverity,
    facts: Map<String, Any?>,
) {
    record(
        AccountingAuditCommands.success(
            actorId = attempt.actorId,
            organisationId = attempt.organisationId,
            action = attempt.action,
            resourceType = attempt.resourceType,
            resourceId = checkNotNull(attempt.resourceId),
            severity = severity,
            facts = facts,
        ),
    )
}

/** The refusals the reference-rate acts share (#444). */
@Suppress("TooManyFunctions") // One function per refusal.
internal object ExchangeRateRefusals {
    /** The most rates one proposal may carry (ADR 0054 decision 8). */
    const val MAX_BATCH = 100

    /** [field] is the entry of a batch decision a refusal is about, as `rate_ids[n]`. */
    fun notFound(field: String? = null) =
        ResourceNotFoundException(
            code = PostingErrorCodes.EXCHANGE_RATE_NOT_FOUND,
            safeDetail = "The reference exchange rate does not exist.",
            field = field,
        )

    fun notPending(field: String? = null) =
        ConflictException(
            code = PostingErrorCodes.EXCHANGE_RATE_NOT_PENDING,
            safeDetail = "The reference exchange rate was already decided.",
            field = field,
        )

    fun notApproved() =
        ConflictException(
            code = PostingErrorCodes.EXCHANGE_RATE_NOT_APPROVED,
            safeDetail = "Only an approved reference exchange rate can be revoked.",
        )

    fun revokerIsApprover() =
        ForbiddenOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_REVOKER_IS_APPROVER,
            safeDetail = "The person who approved a rate cannot revoke it.",
        )

    fun pending(cause: Throwable? = null) =
        ConflictException(
            code = PostingErrorCodes.EXCHANGE_RATE_PENDING,
            safeDetail =
                "A rate for this currency, type and date is already pending; " +
                    "approve, reject or withdraw it.",
            cause = cause,
        )

    fun selfApproval(field: String? = null) =
        ForbiddenOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_SELF_APPROVAL,
            safeDetail = "The person who proposed a rate cannot approve or reject it.",
            field = field,
        )

    fun notTheProposer() =
        ForbiddenOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_NOT_THE_PROPOSER,
            safeDetail = "Only the person who proposed a rate may withdraw it.",
        )

    fun batchInvalid() =
        InvalidOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_BATCH_INVALID,
            safeDetail =
                "A proposal carries 1 to $MAX_BATCH rates, each for a different currency, " +
                    "type and date.",
        )

    fun decisionBatchInvalid(field: String? = null) =
        InvalidOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_BATCH_INVALID,
            safeDetail = "A decision names 1 to $MAX_BATCH rates, each once.",
            field = field,
        )

    fun currencyFunctional() =
        InvalidOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_CURRENCY_FUNCTIONAL,
            safeDetail = "The functional currency has no rate to itself.",
        )
}

/** The refusals the tolerance acts share (#444). */
internal object ExchangeRateToleranceRefusals {
    fun invalid() =
        InvalidOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_INVALID,
            safeDetail =
                "A tolerance is 0 to 10000 basis points and its maximum rate age 0 to 31 days.",
        )

    fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_FOUND,
            safeDetail = "The exchange rate tolerance does not exist.",
        )

    fun notPending() =
        ConflictException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_PENDING,
            safeDetail = "The exchange rate tolerance was already decided.",
        )

    fun pending(cause: Throwable? = null) =
        ConflictException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_PENDING,
            safeDetail =
                "A tolerance for this scope is already pending; approve, reject or withdraw it.",
            cause = cause,
        )

    fun notApproved() =
        ConflictException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_APPROVED,
            safeDetail = "Only an approved exchange rate tolerance can be retired.",
        )

    fun selfApproval() =
        ForbiddenOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_SELF_APPROVAL,
            safeDetail = "The person who proposed a tolerance cannot approve or reject it.",
        )

    fun notTheProposer() =
        ForbiddenOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_THE_PROPOSER,
            safeDetail = "Only the person who proposed a tolerance may withdraw it.",
        )

    fun retirerIsApprover() =
        ForbiddenOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_RETIRER_IS_APPROVER,
            safeDetail =
                "The person who approved a tolerance cannot retire it or approve its replacement.",
        )
}
