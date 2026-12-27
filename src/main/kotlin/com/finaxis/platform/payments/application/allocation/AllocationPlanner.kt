package com.finaxis.platform.payments.application.allocation

import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.AllocationRules
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.RequestedSplit
import com.finaxis.platform.payments.domain.SplitProblem
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

/** Money to split across what the member of [query] can pay, in the tenant's own currency. */
data class AllocationRequest(
    val query: ObligationQuery,
    val amount: BigDecimal,
    val currencyCode: String,
    /** The split a person stated, or null to follow the by-laws. */
    val split: RequestedSplit?,
)

/**
 * Decides where a receipt's money goes (#569, ADR 0067 M5); it writes nothing. A stated split is
 * applied exactly or refused. Without one the by-laws in force on the date give the order and where
 * the excess goes. The caller holds the member's lock, so that what it reads stays true until it
 * applies the plan, and has authorised the act.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class AllocationPlanner(
    private val providers: ObligationProviders,
    private val bylaws: SocietyPolicy,
) {
    /** The plan of [request], whose parts and held money add up to its amount exactly. */
    fun plan(request: AllocationRequest): AllocationPlan {
        val amount = request.amount
        if (amount.signum() <= 0 || !PaymentAmounts.fits(amount, request.currencyCode)) {
            invalid(
                PaymentErrors.AMOUNT_INVALID,
                "The amount is positive and fits the currency.",
            )
        }
        val open = providers.openOf(request.query)
        val split = request.split
        val plan =
            if (split == null) {
                val policy = bylaws.forTenant(request.query.organisationId, request.query.on)
                AllocationRules.byPriority(
                    amount = amount,
                    open = open,
                    priority = policy.paymentAllocationPriority,
                    excess =
                        providers
                            .takeIf { policy.excessMoneyRoute == SAVINGS }
                            ?.excessTargetOf(request.query),
                )
            } else {
                AllocationRules
                    .problemOf(amount, request.currencyCode, open, split)
                    ?.let(::refuse)
                AllocationRules.asStated(open, split)
            }
        return plan.atMinorUnit(request.currencyCode)
    }

    private fun AllocationPlan.atMinorUnit(currencyCode: String) =
        AllocationPlan(
            parts.map {
                it.copy(amount = PaymentAmounts.atMinorUnit(it.amount, currencyCode))
            },
            PaymentAmounts.atMinorUnit(held, currencyCode),
        )

    private fun refuse(problem: SplitProblem): Nothing =
        when (problem) {
            SplitProblem.AMOUNT -> {
                invalid(
                    PaymentErrors.AMOUNT_INVALID,
                    "Each part is positive and fits the currency.",
                )
            }

            SplitProblem.DUPLICATE -> {
                invalid(PaymentErrors.SPLIT_DUPLICATE, "The split names an obligation twice.")
            }

            SplitProblem.UNKNOWN -> {
                invalid(
                    PaymentErrors.SPLIT_UNKNOWN,
                    "A part names nothing that this member can pay.",
                )
            }

            SplitProblem.EXCEEDED -> {
                invalid(
                    PaymentErrors.SPLIT_EXCEEDED,
                    "A part is more than its obligation can take.",
                )
            }

            SplitProblem.TOTAL -> {
                invalid(PaymentErrors.SPLIT_TOTAL, "The split does not add up to the receipt.")
            }
        }

    private companion object {
        /** The by-law route that sends excess to savings; the other is `PAYABLE`. */
        const val SAVINGS = "SAVINGS"
    }
}
