package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a locked account must allow before [DepositMovementService] moves it (ADR 0068 N8). */
@Component
class DepositAccountChecks(
    private val versions: DepositProductVersionStore,
) {
    /** Requires that [account] can pay the amount of [command] now, and answers its terms. */
    fun requirePaysOut(
        command: TransferDepositCommand,
        account: DepositAccount,
    ): DepositTerms {
        requireAmount(command.amount, account.currencyCode)
        if (account.status != DepositAccountStatus.OPEN) {
            conflict(DepositAccountErrors.ACCOUNT_NOT_OPEN, "Nothing leaves the account now.")
        }
        val scope = FamilyScope(account.organisationId, account.family)
        val terms = termsOn(scope, account.depositProductId, command.today)
        val policy = FamilyPolicy.of(account.family)
        if (!policy.paysOut(account.productType, terms, command.today)) {
            conflict(
                DepositAccountErrors.NOT_WITHDRAWABLE_NOW,
                "The product does not let money leave the account on this date.",
            )
        }
        if (account.available - terms.minimumBalance < command.amount) {
            conflict(
                DepositAccountErrors.BALANCE_INSUFFICIENT,
                "The account does not have that much available above its minimum balance.",
            )
        }
        return terms
    }

    /** Requires that [account] is in use. */
    fun requireNotClosed(account: DepositAccount) {
        if (account.status == DepositAccountStatus.CLOSED) {
            conflict(DepositAccountErrors.ACCOUNT_CLOSED, "The account is closed.")
        }
    }

    /** Requires a positive [amount] of the currency. */
    fun requireAmount(
        amount: BigDecimal,
        currencyCode: String,
    ) {
        if (amount.signum() <= 0 || !DepositAmounts.fits(amount, currencyCode)) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
    }

    /** The approved terms of the product [productId] in force on [today]. */
    fun termsOn(
        scope: FamilyScope,
        productId: UUID,
        today: LocalDate,
    ): DepositTerms =
        versions.inForce(scope, productId, today)?.terms
            ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
}
