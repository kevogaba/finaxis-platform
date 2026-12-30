package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DayCount
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.EarningTerm
import com.finaxis.platform.deposits.domain.TermInstruction
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What becomes of a term's money when it ends. */
data class TermMaturity(
    val instruction: TermInstruction,
    /** Exactly for [TermInstruction.TRANSFER]: another savings account of the member. */
    val transferToAccountId: UUID? = null,
    /** Who signed for paying a joint, group or company member out, by member id. */
    val signedBy: Set<UUID> = emptySet(),
)

/** One term of a fixed or call deposit, and the rules it was placed under (`V133`). */
data class DepositTerm(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val currencyCode: String,
    val principal: BigDecimal,
    /** What the principal earns a year, whatever the product states since. */
    val ratePercent: BigDecimal,
    val dayCount: DayCount,
    /** The part of the interest a member keeps who ends the term early. */
    val earlyInterestPercent: BigDecimal,
    /** Exactly for a fixed deposit. */
    val termMonths: Int?,
    /** Exactly for a call deposit. */
    val callNoticeDays: Int?,
    val placedOn: LocalDate,
    /** The first day that no longer earns; of a call deposit once it was called. */
    val maturesOn: LocalDate?,
    val calledOn: LocalDate?,
    val maturity: TermMaturity?,
    val status: DepositTermStatus,
    val endedOn: LocalDate?,
    val forfeitedInterest: BigDecimal?,
    val rolledFromTermId: UUID?,
    val rowVersion: Long,
) {
    /** The term as it earns while it runs. */
    internal fun earning() = EarningTerm(principal, ratePercent, dayCount, placedOn, maturesOn)

    override fun toString(): String = "DepositTerm(id=$id, status=$status)"
}

/** A term to start on [placedOn] for the locked account [account], under [version]. */
data class NewDepositTerm(
    val account: DepositAccount,
    val version: DepositProductVersion,
    val principal: BigDecimal,
    val ratePercent: BigDecimal,
    val termMonths: Int?,
    val placedOn: LocalDate,
    val maturity: TermMaturity?,
    val actorId: UUID,
    val rolledFromTermId: UUID? = null,
) {
    /** The first day the term no longer earns, or null while a call deposit is not called. */
    val maturesOn: LocalDate? get() = termMonths?.let { placedOn.plusMonths(it.toLong()) }

    override fun toString(): String = "NewDepositTerm(placedOn=$placedOn)"
}

/** A term that is over, by the ids of what has to be locked to end it. */
data class DueTerm(
    val termId: UUID,
    val depositAccountId: UUID,
    val memberId: UUID,
    val transferToAccountId: UUID?,
)

/** The persistence port of `deposit_term` (`V133`), scoped to one tenant. */
interface DepositTermStore {
    /** Starts [term], whose account has none that runs. */
    fun place(term: NewDepositTerm): DepositTerm

    /** The term of the locked [account] that runs, locked too, or null. */
    fun running(account: DepositAccount): DepositTerm?

    /** The terms of [scope] that run and are over on [day], by id. */
    fun over(
        scope: InterestScope,
        day: LocalDate,
    ): List<DueTerm>

    /** Records what becomes of the money of [term], which the caller holds. */
    fun instruct(
        term: DepositTerm,
        maturity: TermMaturity,
        actorId: UUID,
    ): DepositTerm

    /** Records that the call deposit [term], which the caller holds, was called on [day]. */
    fun call(
        term: DepositTerm,
        day: LocalDate,
        maturity: TermMaturity,
        actorId: UUID,
    ): DepositTerm

    /** Ends [term], which the caller holds, on the day and for the reason [ending] states. */
    fun end(
        term: DepositTerm,
        ending: TermEnding,
        actorId: UUID,
    ): DepositTerm

    /** A page of the terms of the account [accountId], newest first. */
    fun page(
        scope: FamilyScope,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositTerm>
}

/** How a term ended; [forfeited] is set exactly when it ended early. */
data class TermEnding(
    val status: DepositTermStatus,
    val on: LocalDate,
    val forfeited: BigDecimal? = null,
) {
    override fun toString(): String = "TermEnding(status=$status, on=$on)"
}

/** The product and branch whose interest is worked out together with this account's. */
internal fun DepositAccount.interestScope() =
    InterestScope(
        organisationId = organisationId,
        productId = depositProductId,
        branchId = branchId,
        family = family,
        productType = productType,
        currencyCode = currencyCode,
    )
