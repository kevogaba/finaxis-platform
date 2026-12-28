package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.ratePercentOf
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A term to start: of [principal], for [months] when it is a fixed deposit. */
data class TermStart(
    val principal: BigDecimal,
    val months: Int?,
    val on: LocalDate,
    val maturity: TermMaturity?,
    val actorId: UUID,
    val rolledFromTermId: UUID? = null,
) {
    override fun toString(): String = "TermStart(on=$on)"
}

/**
 * Starts a term, placed by a person or rolled over, under the terms in force on its first day,
 * whose rate for the principal it keeps (ADR 0068 N7).
 */
@Component
class TermStarts(
    private val versions: DepositProductVersionStore,
    private val terms: DepositTermStore,
) {
    /** Starts [start] on [account], which the caller holds with its [member]. */
    fun start(
        account: DepositAccount,
        member: LockedDepositor,
        start: TermStart,
    ): DepositTerm {
        if (!member.mayPayIn) {
            conflict(
                DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                "The member is leaving or has left.",
            )
        }
        val version =
            versions.inForce(
                FamilyScope(account.organisationId, account.family),
                account.depositProductId,
                start.on,
            ) ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        if (!offers(account.productType, version.terms, start.months)) {
            invalid(
                DepositTermErrors.LENGTH_INVALID,
                "A fixed deposit states months within the product's shortest and longest term; " +
                    "a call deposit states none.",
            )
        }
        if (start.principal.signum() <= 0) {
            conflict(DepositTermErrors.NOTHING_TO_PLACE, "The account holds no money to place.")
        }
        return terms.place(
            NewDepositTerm(
                account = account,
                version = version,
                principal = start.principal,
                ratePercent = version.terms.ratePercentOf(start.principal),
                termMonths = start.months,
                placedOn = start.on,
                maturity = start.maturity,
                actorId = start.actorId,
                rolledFromTermId = start.rolledFromTermId,
            ),
        )
    }

    private fun offers(
        type: DepositProductType,
        terms: DepositTerms,
        months: Int?,
    ): Boolean =
        if (type == DepositProductType.FIXED) {
            months != null &&
                months in checkNotNull(terms.termMonthsMin)..checkNotNull(terms.termMonthsMax)
        } else {
            months == null
        }
}
