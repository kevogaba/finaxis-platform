package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.term.DepositTermErrors
import com.finaxis.platform.deposits.application.term.interestScope
import com.finaxis.platform.deposits.domain.DepositAmounts
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Pays one savings account what it has earned outside the day's own payment: when its term ends
 * early (#596), or when its money leaves for good (#599). The caller holds the account.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class EarnedInterestSettlement(
    private val runs: InterestRunStore,
    private val versions: DepositProductVersionStore,
    private val payments: InterestPayments,
) {
    /** Whether a day before [today] is not worked out for [account]. */
    @Transactional(propagation = Propagation.SUPPORTS)
    fun isBehind(
        account: DepositAccount,
        today: LocalDate,
    ): Boolean = runs.nextDay(account.interestScope())?.isBefore(today) == true

    /** Refuses while the interest of [account] up to yesterday is not worked out. */
    fun requireWorkedOut(
        account: DepositAccount,
        today: LocalDate,
    ) {
        if (isBehind(account, today)) {
            conflict(
                DepositTermErrors.INTEREST_BEHIND,
                "The interest up to yesterday is not worked out yet; try again shortly.",
            )
        }
    }

    /**
     * Adds what [account] earned, less the tax and [forfeited], to its balance; nothing below one
     * minor unit. [part] names the payment for good.
     */
    fun settle(
        account: DepositAccount,
        part: UUID,
        today: LocalDate,
        actorId: UUID,
        forfeited: BigDecimal = BigDecimal.ZERO,
    ) {
        if (account.accruedInterest < DepositAmounts.minorUnit(account.currencyCode)) return
        val taxPercent =
            payments.taxPercent(account.organisationId, today)
                ?: conflict(
                    DepositTermErrors.TAX_NOT_STATED,
                    "The regulatory pack states no withholding tax on interest.",
                )
        val version =
            versions.inForce(
                FamilyScope(account.organisationId, account.family),
                account.depositProductId,
                today,
            ) ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        val run =
            runs.newestFinished(account.interestScope())
                ?: conflict(
                    DepositTermErrors.INTEREST_BEHIND,
                    "The interest of the account has not been worked out yet.",
                )
        payments.payTerm(
            InterestPayout(run, version.terms.mappingSetId, part, today, actorId),
            account,
            taxPercent,
            forfeited,
        )
    }
}
