package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Why money is payable to a member who gets it into their savings. */
enum class PayableOrigin(
    /** What the posting's narrative calls it. */
    val label: String,
    /** What is posted. */
    val event: DepositPostingEvent,
) {
    /** A dividend on their shares. */
    DIVIDEND("Dividend", DepositPostingEvent.DIVIDEND_TO_SAVINGS),

    /** A loan they were granted. */
    LOAN("Loan", DepositPostingEvent.LOAN_TO_SAVINGS),
}

/** What is owed to a member in [branchId] and goes into their savings. */
data class PayableCredit(
    val organisationId: UUID,
    val actorId: UUID,
    val memberId: UUID,
    val branchId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    /** The journal that made it payable. */
    val payableJournalId: UUID,
    val origin: PayableOrigin,
    /** What it settles. */
    val sourceId: UUID,
    /** The posting's name for good, as the movement carries it. */
    val reference: String,
) {
    override fun toString(): String = "PayableCredit(origin=$origin, sourceId=$sourceId)"
}

/** The account that took the money, and the posting. */
data class CreditedPayable(
    val account: DepositAccount,
    val receipt: PostingReceipt,
)

/**
 * Pays what is payable to a member into their savings (#594, #610, ADR 0068 N3): their oldest open
 * ordinary account. It answers null, and nothing is written, when they have none or are leaving, or
 * when the savings product does not take the money from the very account it was credited to. Money
 * taken from another one would leave the society owing what it has paid.
 */
@Component
class PayableToSavings(
    private val members: DepositMembers,
    private val dues: DepositDues,
    private val versions: DepositProductVersionStore,
    private val mappingSets: AccountMappingSets,
    private val movements: DepositMovementService,
    private val ledger: DepositLedgerPosting,
) {
    /** Pays [credit] in, or answers null. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun pay(credit: PayableCredit): CreditedPayable? {
        val member =
            members
                .lockAdmitted(credit.organisationId, credit.memberId)
                ?.takeIf { it.mayPayIn } ?: return null
        val today = member.businessDate
        val savings = dues.savingsOf(credit.organisationId, credit.memberId, today)
        if (savings == null || savings.currencyCode != credit.currencyCode) return null
        return setFor(credit, savings, today)?.let { payInto(credit, savings, it) }
    }

    /** Pays into the savings account [savings], posted by the mapping set [set]. */
    private fun payInto(
        credit: PayableCredit,
        savings: DepositAccount,
        set: UUID,
    ): CreditedPayable {
        val received =
            movements.receive(
                ReceiveDepositCommand(
                    organisationId = credit.organisationId,
                    actorId = credit.actorId,
                    accountId = savings.id,
                    amount = credit.amount,
                    sourceReference = credit.reference,
                ),
            ) { ledger.payable(PayablePosting(credit, it, set)) }
        return CreditedPayable(savings, received.receipt)
    }

    /** The set of the terms of [savings], or null when its rule would post anywhere else. */
    private fun setFor(
        credit: PayableCredit,
        savings: DepositAccount,
        today: LocalDate,
    ): UUID? {
        val organisationId = credit.organisationId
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
                    eventCode = credit.origin.event.name,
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
                credit.payableJournalId,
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
