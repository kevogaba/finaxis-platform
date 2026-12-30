package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.interest.EarnedInterestSettlement
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Adds all that a savings account earned to it, before its whole balance leaves for good. */
@Component
class FinalInterest(
    private val endings: TermEndings,
    private val interest: EarnedInterestSettlement,
) {
    /**
     * Pays the locked [account] what it earned up to yesterday, less the tax; a term that runs ends
     * and gives up nothing, because the member did not ask for it. [part] names the payment.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun addTo(
        account: DepositAccount,
        part: UUID,
        today: LocalDate,
        actorId: UUID,
    ) {
        if (account.termRunning) {
            endings.endEarly(account, actorId, keepsAll = true)
        } else {
            interest.requireWorkedOut(account, today)
            interest.settle(account, part, today, actorId)
        }
    }
}
