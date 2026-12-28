package com.finaxis.platform.deposits.application.charge

import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.interest.InterestRunStore
import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.MonthChargeKind
import com.finaxis.platform.deposits.domain.TERM_TYPES
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** The types whose products may state charges: savings a member can use. */
private val CHARGED = FamilyPolicy.all.flatMap { it.accruingTypes }.toSet() - TERM_TYPES

/**
 * Takes the monthly charges once the business date has left a month (#597, ADR 0068 N8). They are
 * dated on the day they are taken, under the terms in force when the month ended. How far they are
 * is stored, so running it again goes on where it stopped.
 */
@Component
class DepositChargeTask(
    private val scopes: InterestRunStore,
    private val versions: DepositProductVersionStore,
    private val charges: MonthCharges,
    private val transactions: PostingTransactions,
    private val tenants: DepositTenantLookup,
) : DayLeftTask {
    override val name = "deposit-charges"

    /** One product or branch that fails, such as for a missing account, stops no other. */
    override fun dayLeft(
        organisationId: UUID,
        businessDate: LocalDate,
    ) {
        val current = tenants.currentBusinessDate(organisationId) ?: return
        val months =
            generateSequence(YearMonth.from(businessDate)) { it.plusMonths(1) }
                .takeWhile { it < YearMonth.from(current) }
                .toList()
        if (months.isEmpty()) return
        val failures =
            scopes.scopes(organisationId, CHARGED).mapNotNull { scope ->
                runCatching { months.forEach { chargeMonth(scope, it) } }
                    .onFailure {
                        logger.warn(
                            "deposits.charges_failed organisation={} product={} branch={} " +
                                "failure={}",
                            organisationId,
                            scope.productId,
                            scope.branchId,
                            it.javaClass.name,
                        )
                    }.exceptionOrNull()
            }
        failures.firstOrNull()?.let { throw it }
    }

    private fun chargeMonth(
        scope: InterestScope,
        month: YearMonth,
    ) {
        val family = FamilyScope(scope.organisationId, scope.family)
        val terms = versions.inForce(family, scope.productId, month.atEndOfMonth())?.terms ?: return
        MonthChargeKind.entries
            .filter { MonthCharges.amountOf(it, terms).signum() > 0 }
            .forEach { kind ->
                val charge = MonthCharge(scope, kind, month)
                do {
                    var more = false
                    transactions.run("Taking the charges of a month") {
                        more = charges.chargeBatch(charge, terms)
                    }
                } while (more)
            }
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(DepositChargeTask::class.java)
    }
}
