package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.DividendPayout
import com.finaxis.platform.shares.DividendPayoutRoute
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Pays a dividend on shares into the member's savings (#594, ADR 0068 N3): their oldest open
 * ordinary account. It stays payable, and nothing is written, when they have none or are leaving,
 * or when the savings product does not take it from the very account the dividend was credited to.
 * Money taken from another one would leave the society owing what it has paid.
 */
@Component
class DividendToSavings(
    private val members: DepositMembers,
    private val dues: DepositDues,
    private val versions: DepositProductVersionStore,
    private val mappingSets: AccountMappingSets,
    private val movements: DepositMovementService,
    private val ledger: DepositLedgerPosting,
) : DividendPayout {
    override val route: DividendPayoutRoute = DividendPayoutRoute.SAVINGS

    @Transactional(propagation = Propagation.MANDATORY)
    override fun pay(payment: DividendPayment): PostingReceipt? {
        val member =
            members
                .lockAdmitted(payment.organisationId, payment.memberId)
                ?.takeIf { it.mayPayIn } ?: return null
        val today = member.businessDate
        val savings = dues.savingsOf(payment.organisationId, payment.memberId, today)
        if (savings == null || savings.currencyCode != payment.currencyCode) return null
        return setFor(payment, savings, today)?.let { credit(payment, savings, it) }
    }

    /** Pays into the savings account [savings], posted by the mapping set [set]. */
    private fun credit(
        payment: DividendPayment,
        savings: DepositAccount,
        set: UUID,
    ): PostingReceipt {
        val reference = DepositReferences.dividend(payment.allocationId, payment.attempt)
        return movements
            .receive(
                ReceiveDepositCommand(
                    organisationId = payment.organisationId,
                    actorId = payment.actorId,
                    accountId = savings.id,
                    amount = payment.amount,
                    sourceReference = reference,
                ),
            ) {
                ledger.dividend(
                    DividendPosting(
                        allocationId = payment.allocationId,
                        reference = reference,
                        fromBranchId = payment.branchId,
                        to = it,
                        amount = payment.amount,
                        mappingSetId = set,
                        actorId = payment.actorId,
                    ),
                )
            }.receipt
    }

    /** The set of the terms of [savings], or null when its rule would post anywhere else. */
    private fun setFor(
        payment: DividendPayment,
        savings: DepositAccount,
        today: LocalDate,
    ): UUID? {
        val organisationId = payment.organisationId
        val set =
            versions
                .inForce(
                    FamilyScope(organisationId, savings.family),
                    savings.depositProductId,
                    today,
                )?.terms
                ?.mappingSetId ?: return null

        fun postsTo(
            side: PostingSide,
            account: UUID?,
        ) = account != null &&
            mappingSets.postsOnly(
                organisationId,
                ProductPosting(
                    eventCode = DepositPostingEvent.DIVIDEND_TO_SAVINGS.name,
                    productClass = savings.productType.name,
                    mappingSetId = set,
                    side = side,
                ),
                today,
                account,
            )
        val credited =
            mappingSets.accountPosted(
                organisationId,
                payment.dividendJournalId,
                AccountRole.MEMBER_PAYABLE,
            )
        // The debit is asked first: it is false for a set that is not approved any more.
        return set.takeIf {
            postsTo(PostingSide.DEBIT, credited) &&
                postsTo(
                    PostingSide.CREDIT,
                    mappingSets.accountOf(
                        organisationId,
                        set,
                        FamilyPolicy.of(savings.family).controlRole,
                    ),
                )
        }
    }
}
