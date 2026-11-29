package com.finaxis.platform.accounting.domain

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import java.time.Instant
import java.time.LocalDate

/**
 * Derives and validates the dates of a financial transaction from the tenant business date and the
 * caller's optional overrides.
 *
 * Pure by design: no persistence, no clock, no permission checks, so every rule in
 * `docs/architecture/accounting-dates-and-periods.md` is unit-testable without Spring. The
 * permission gate for a backdated posting lives in
 * [com.finaxis.platform.accounting.application.PostingPeriodResolver], which knows the actor.
 */
object PostingDatePolicy {
    /** Raised when a posting date follows the tenant business date. */
    const val POSTING_DATE_IN_FUTURE = "accounting.posting_date_in_future"

    /** Raised when a transaction date follows the tenant business date. */
    const val TRANSACTION_DATE_IN_FUTURE = "accounting.transaction_date_in_future"

    /** Raised when the tenant business date is not open for posting. */
    const val BUSINESS_DATE_NOT_OPEN = "accounting.business_date_not_open"

    /**
     * Derives the full [AccountingDates] set: every omitted date is the business date.
     *
     * Pure derivation and validation of what the caller asserted - a posting date or transaction
     * date after the business date is rejected - and deliberately **not** the open-day gate. The
     * engine derives the dates before its idempotency claim, and a replay of a posting already
     * recorded must be answered even once the day has started closing, so the question "may a new
     * current-dated posting land today" is asked by [requireOpenForPosting] after the claim, for a
     * genuinely new posting only (#357). A backdated posting is allowed here and gated on
     * permission by the caller, so close-of-business does not deadlock corrections.
     */
    fun derive(
        request: PostingDateRequest,
        businessDate: AccountingBusinessDate,
        recordedAt: Instant,
    ): AccountingDates {
        val today = businessDate.businessDate
        val postingDate = request.postingDate ?: today
        val transactionDate = request.transactionDate ?: today
        rejectFuturePostingDate(postingDate, today)
        rejectFutureTransactionDate(transactionDate, today)
        return AccountingDates(
            businessDate = today,
            transactionDate = transactionDate,
            valueDate = request.valueDate ?: today,
            postingDate = postingDate,
            recordedAt = recordedAt,
        )
    }

    /**
     * Rejects a current-dated [postingDate] while [businessDate] is not open for posting.
     *
     * The open-day gate, and only for a new posting: it is called by
     * [com.finaxis.platform.accounting.application.PostingPeriodResolver.lockAndValidate], from a
     * `business_date` row that transaction now holds `FOR SHARE`, which the engine reaches only
     * after its claim found the request new. A replay never reaches it, so a faithful retry after
     * close-of-business started returns the original receipt rather than a refusal (#357). Until
     * then [derive] applied it before the claim as well, and that pre-claim call is what refused
     * the replay.
     *
     * A backdated posting is deliberately admitted while the day is closing: close-of-business must
     * not deadlock corrections into a still-open prior period.
     */
    fun requireOpenForPosting(
        postingDate: LocalDate,
        businessDate: AccountingBusinessDate,
    ) {
        val isCurrent =
            classify(postingDate, businessDate.businessDate) == PostingDateClassification.CURRENT
        if (isCurrent && !businessDate.postingAllowed) {
            throw ConflictException(
                code = BUSINESS_DATE_NOT_OPEN,
                safeDetail = "The organisation business date is not open for posting.",
            )
        }
    }

    /** Classifies [postingDate] against [businessDate] for the prior-period permission gate. */
    fun classify(
        postingDate: LocalDate,
        businessDate: LocalDate,
    ): PostingDateClassification =
        when {
            postingDate.isAfter(businessDate) -> PostingDateClassification.FUTURE_DATED
            postingDate.isBefore(businessDate) -> PostingDateClassification.BACKDATED
            else -> PostingDateClassification.CURRENT
        }

    private fun rejectFuturePostingDate(
        postingDate: LocalDate,
        businessDate: LocalDate,
    ) {
        if (postingDate.isAfter(businessDate)) {
            throw InvalidOperationException(
                code = POSTING_DATE_IN_FUTURE,
                safeDetail = "A posting date may not follow the organisation business date.",
            )
        }
    }

    private fun rejectFutureTransactionDate(
        transactionDate: LocalDate,
        businessDate: LocalDate,
    ) {
        if (transactionDate.isAfter(businessDate)) {
            throw InvalidOperationException(
                code = TRANSACTION_DATE_IN_FUTURE,
                safeDetail = "A transaction date may not follow the organisation business date.",
            )
        }
    }
}
