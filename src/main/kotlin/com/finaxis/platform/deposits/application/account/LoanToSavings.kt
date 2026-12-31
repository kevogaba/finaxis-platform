package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.CreditedSavings
import com.finaxis.platform.deposits.SavingsCredit
import com.finaxis.platform.deposits.SavingsCredits
import com.finaxis.platform.deposits.domain.DepositReferences
import org.springframework.stereotype.Component

/** Pays a loan into the member's savings (#610, ADR 0069 N13). */
@Component
class LoanToSavings(
    private val savings: PayableToSavings,
) : SavingsCredits {
    override fun credit(credit: SavingsCredit): CreditedSavings? =
        savings
            .pay(
                PayableCredit(
                    organisationId = credit.organisationId,
                    actorId = credit.actorId,
                    memberId = credit.memberId,
                    branchId = credit.fromBranchId,
                    amount = credit.amount,
                    currencyCode = credit.currencyCode,
                    payableJournalId = credit.sourceJournalId,
                    origin = PayableOrigin.LOAN,
                    sourceId = credit.sourceId,
                    reference = DepositReferences.loan(credit.sourceId),
                ),
            )?.let { CreditedSavings(it.account.id) }
}
