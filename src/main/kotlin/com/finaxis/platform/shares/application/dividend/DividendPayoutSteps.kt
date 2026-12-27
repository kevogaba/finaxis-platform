package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.DividendPayout
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.account.ReinvestDividendCommand
import com.finaxis.platform.shares.application.account.ShareMovementService
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.product.ShareProductErrors
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Which dividend is paid out, and for whom. */
data class DividendPayoutId(
    val organisationId: UUID,
    val declarationId: UUID,
    val actorId: UUID,
)

/** Nothing of an allocation was posted, so that its posting transaction ends with no trace. */
class NothingPostedException : RuntimeException("Nothing of the allocation was posted.")

/**
 * The units of work of a payout. Each locks the declaration first, so that no payout runs beside
 * another of the same dividend or beside its reversal, then the member and the shares (S12).
 */
@Component
@Suppress("LongParameterList") // What one payment reads and writes; each is used directly.
class DividendPayoutSteps(
    private val declarations: DividendDeclarationStore,
    private val store: DividendPayoutStore,
    private val movements: ShareMovementService,
    private val mapping: DividendMapping,
    private val payouts: List<DividendPayout>,
    private val bylaws: SocietyPolicy,
    private val tenants: ShareTenantLookup,
) {
    /** Where the by-laws in force send the dividend of a member who chose nothing. */
    @Transactional(readOnly = true)
    fun defaultRoute(organisationId: UUID): DividendPayoutRoute {
        val today =
            tenants.currentBusinessDate(organisationId)
                ?: conflict(
                    ShareProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        return DividendPayoutRoute.valueOf(
            bylaws.forTenant(organisationId, today).dividendDefaultPayoutRoute,
        )
    }

    /** The next allocations to pay after the allocation [after], none once it is not posted. */
    @Transactional(readOnly = true)
    fun owed(
        payout: DividendPayoutId,
        after: UUID?,
    ): List<DividendToPay> =
        declarations
            .find(payout.organisationId, payout.declarationId)
            ?.takeIf { it.status == DividendDeclarationStatus.POSTED }
            ?.let { store.owed(it, after, PAGE_SIZE) }
            .orEmpty()

    /**
     * Pays the allocation [allocationId] by [route], after what it owes for unpaid shares, and
     * returns the last receipt. One that unpaid shares take whole went into shares, whatever the
     * route.
     *
     * @throws NothingPostedException when that posts nothing, or nobody serves the route
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun pay(
        payout: DividendPayoutId,
        allocationId: UUID,
        route: DividendPayoutRoute,
    ): PostingReceipt {
        val (declaration, owed) = locked(payout, allocationId) ?: nothingPosted()
        val arrears = payUnpaidShares(payout, owed)
        val net = if (owed.net.signum() == 0) null else payNet(payout, owed, route)
        val last = net ?: arrears ?: nothingPosted()
        val taken = if (owed.net.signum() == 0) DividendPayoutRoute.REINVEST else route
        store.routed(declaration, allocationId, taken, payout.actorId)
        return last
    }

    private fun payUnpaidShares(
        payout: DividendPayoutId,
        owed: DividendToPay,
    ): PostingReceipt? =
        owed.arrearsToShares.takeIf { it.signum() > 0 }?.let {
            val reference = ShareMovementService.DIVIDEND_ARREARS_REFERENCE
            buy(payout, owed, owed.arrearsProductId, it, reference)
        }

    /** Pays what is left by [route]; null when it stays payable. */
    private fun payNet(
        payout: DividendPayoutId,
        owed: DividendToPay,
        route: DividendPayoutRoute,
    ): PostingReceipt? =
        when (route) {
            DividendPayoutRoute.PAYABLE -> {
                null
            }

            DividendPayoutRoute.REINVEST -> {
                val reference = ShareMovementService.DIVIDEND_REFERENCE
                buy(payout, owed, owed.shareProductId, owed.net, reference)
            }

            else -> {
                payouts.singleOrNull { it.route == route }?.pay(owed.payment(payout))
                    ?: nothingPosted()
            }
        }

    /** The posted declaration, locked, and what the allocation is still owed, if both hold. */
    private fun locked(
        payout: DividendPayoutId,
        allocationId: UUID,
    ): Pair<DividendDeclaration, DividendToPay>? =
        declarations
            .find(payout.organisationId, payout.declarationId, forUpdate = true)
            ?.takeIf { it.status == DividendDeclarationStatus.POSTED }
            ?.let { declaration ->
                store.owed(declaration, allocationId)?.let { declaration to it }
            }

    private fun nothingPosted(): Nothing = throw NothingPostedException()

    private fun buy(
        payout: DividendPayoutId,
        owed: DividendToPay,
        productId: UUID?,
        amount: BigDecimal,
        reference: String,
    ): PostingReceipt? =
        movements.reinvest(
            ReinvestDividendCommand(
                organisationId = payout.organisationId,
                actorId = payout.actorId,
                memberId = owed.memberId,
                shareProductId =
                    mapping.productToBuy(
                        payout.organisationId,
                        DividendPurchase(owed.journalEntryId, productId),
                    ),
                amount = amount,
                sourceReference = "$reference${owed.allocationId}",
            ),
        )

    private fun DividendToPay.payment(payout: DividendPayoutId) =
        DividendPayment(
            organisationId = payout.organisationId,
            actorId = payout.actorId,
            memberId = memberId,
            shareAccountId = shareAccountId,
            branchId = branchId,
            allocationId = allocationId,
            attempt = rowVersion,
            shareProductId = shareProductId,
            dividendJournalId = journalEntryId,
            amount = net,
            currencyCode = currencyCode,
        )

    private companion object {
        const val PAGE_SIZE = 200
    }
}
