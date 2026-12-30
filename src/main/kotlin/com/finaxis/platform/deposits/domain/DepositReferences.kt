package com.finaxis.platform.deposits.domain

import java.time.YearMonth
import java.util.UUID

/** The source references that deposits gives its own movements; no payment may use one. */
@Suppress("TooManyFunctions") // One name for each kind.
object DepositReferences {
    /** What the reference of an undoing starts with, before the movement's id. */
    const val REVERSAL = "reversal:"

    private const val TRANSFER = "transfer:"
    private const val OPENING = "opening:"
    private const val INTEREST = "interest:"
    private const val DECLARED = "bosa-interest:"
    private const val DIVIDEND = "dividend:"
    private const val WITHDRAWAL = "withdrawal:"
    private const val CHARGE = "charge:"
    private const val UNCLAIMED = "unclaimed:"
    private const val REFUND = "refund:"
    private const val OFFSET = "offset:"
    private const val LOAN = "loan:"
    private const val LEAVER_INTEREST = "leaver-interest:"

    private val RESERVED =
        listOf(
            REVERSAL,
            TRANSFER,
            OPENING,
            INTEREST,
            DECLARED,
            DIVIDEND,
            WITHDRAWAL,
            CHARGE,
            UNCLAIMED,
            REFUND,
            OFFSET,
            LEAVER_INTEREST,
            LOAN,
        )

    /** Whether [reference] looks like one of these. */
    fun isReserved(reference: String): Boolean = RESERVED.any(reference::startsWith)

    /** The undoing of the movement [movementId]. */
    fun reversalOf(movementId: UUID): String = "$REVERSAL$movementId"

    /** Both sides of the transfer [transferId]. */
    fun transfer(transferId: UUID): String = "$TRANSFER$transferId"

    /** Every account the opening batch [batchId] brought in. */
    fun opening(batchId: UUID): String = "$OPENING$batchId"

    /** Every account that was paid its interest after the run [runId]. */
    fun interest(runId: UUID): String = "$INTEREST$runId"

    /** Every account that was paid its share of the declaration [declarationId]. */
    fun declared(declarationId: UUID): String = "$DECLARED$declarationId"

    /** The [attempt] to pay the share [allocationId] of a declaration somewhere else. */
    fun declaredShare(
        allocationId: UUID,
        attempt: Int,
    ): String = "$DECLARED$allocationId:$attempt"

    /** The [attempt] to pay the dividend [allocationId] into savings. */
    fun dividend(
        allocationId: UUID,
        attempt: Long,
    ): String = "$DIVIDEND$allocationId:$attempt"

    /** The payout [disbursementId] of a loan into savings. */
    fun loan(disbursementId: UUID): String = "$LOAN$disbursementId"

    /** The withdrawal [withdrawalId] and its payout. */
    fun withdrawal(withdrawalId: UUID): String = "$WITHDRAWAL$withdrawalId"

    /** The charge for the withdrawal [withdrawalId]. */
    fun withdrawalCharge(withdrawalId: UUID): String = "$CHARGE$WITHDRAWAL$withdrawalId"

    /** The charge of [kind] for [month], once for each account. */
    fun monthCharge(
        kind: MonthChargeKind,
        month: YearMonth,
    ): String = "$CHARGE${kind.name.lowercase()}:$month"

    /** What the unclaimed asset case [caseId] took from its account. */
    fun unclaimed(caseId: UUID): String = "$UNCLAIMED$caseId"

    /** What the case [caseId] gave back to a member who returned. */
    fun unclaimedRestored(caseId: UUID): String = "${UNCLAIMED}restored:$caseId"

    /** What the exit [exitId] took from each account of the member. */
    fun leaving(exitId: UUID): String = "$REFUND$exitId"

    /** The [attempt] to pay the refund [refundId] out. */
    fun refund(
        refundId: UUID,
        attempt: Int,
    ): String = "$REFUND$refundId:$attempt"

    /** The refund that [reference], made by [refund], pays, or null for another one. */
    fun refundOf(reference: String): UUID? =
        reference
            .takeIf { it.startsWith(REFUND) }
            ?.removePrefix(REFUND)
            ?.substringBeforeLast(':')
            ?.let(UUID::fromString)

    /** The [part] of a loan that the offset [offsetId] paid. */
    fun offset(
        offsetId: UUID,
        part: OffsetPart,
    ): String = "$OFFSET$offsetId:${part.name.lowercase()}"

    /** The interest the account [accountId] earned since the last declared year. */
    fun leaverInterest(accountId: UUID): String = "$LEAVER_INTEREST$accountId"

    /** The withdrawal that [reference], made by [withdrawal], names, or null for another one. */
    fun withdrawalOf(reference: String): UUID? =
        reference
            .takeIf { it.startsWith(WITHDRAWAL) }
            ?.removePrefix(WITHDRAWAL)
            ?.let(UUID::fromString)

    /** The share that [reference], made by [declaredShare], pays, or null for another one. */
    fun shareOf(reference: String): UUID? =
        reference
            .takeIf { it.startsWith(DECLARED) }
            ?.removePrefix(DECLARED)
            ?.substringBeforeLast(':')
            ?.let(UUID::fromString)
}
