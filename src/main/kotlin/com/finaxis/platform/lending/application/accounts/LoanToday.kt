package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A loan as it is on the business date, whether or not the daily run has reached it. */
data class LoanAsOfToday(
    /** The loan with the interest of every day before today. */
    val earned: LoanAccount,
    /** The charges that fell due and are not on it yet. */
    val charges: List<DueLoanCharge>,
    val today: LocalDate,
) {
    /** The loan with those charges too: what the member owes. */
    val loan: LoanAccount
        get() {
            val fees = LoanParts(fees = charges.sumOf { it.amount })
            val position = earned.position
            return earned.copy(position = position.copy(owed = position.owed + fees))
        }
}

/** The rules under which the loans of one product version earn and are charged. */
data class LoanEarningRules(
    val version: LoanProductVersion,
    val delinquency: Lazy<DelinquencyRule>,
) {
    /** What the interest of a loan with [schedule] is worked out from. */
    fun basisOf(
        schedule: List<LoanInstalment>,
        pending: List<DueLoanCharge>,
    ) = AccrualBasis(schedule, version.terms.interest, delinquency, pending)
}

/** Works out what loans are today; it writes nothing. */
@Component
class LoanToday(
    private val loans: LoanAccountStore,
    private val earnings: LoanEarningsStore,
    private val versions: LoanProductVersionStore,
    private val regulations: RegulatoryPolicy,
    private val tenants: LendingTenantLookup,
) {
    /** [loan] as it is today. */
    fun of(loan: LoanAccount): LoanAsOfToday {
        val today = tenants.requireBusinessDate(loan.organisationId)
        if (loan.status != LoanStatus.ACTIVE) return LoanAsOfToday(loan, emptyList(), today)
        val rules = rulesOf(loan.organisationId, loan.productVersionId, today)
        val schedule = loans.runningSchedule(loan)
        val charges = chargesOf(loan, rules, schedule, today)
        return LoanAsOfToday(
            LoanAccrual.through(loan, rules.basisOf(schedule, charges), today.minusDays(1)),
            charges,
            today,
        )
    }

    /** The rules of the product version [versionId], with the law in force on [day]. */
    fun rulesOf(
        organisationId: UUID,
        versionId: UUID,
        day: LocalDate,
    ) = LoanEarningRules(
        checkNotNull(versions.find(organisationId, versionId)),
        lazy {
            val law = regulations.forTenant(organisationId, day).lending
            DelinquencyRule(law.loanDelinquentAfterDays(), law.delinquentInterestCapped())
        },
    )

    private fun chargesOf(
        loan: LoanAccount,
        rules: LoanEarningRules,
        schedule: List<LoanInstalment>,
        today: LocalDate,
    ): List<DueLoanCharge> {
        if (schedule.none { it.dueOn <= today && it.feesDue.signum() > 0 }) return emptyList()
        val requested = earnings.requested(loan.organisationId, setOf(loan.id)).getValue(loan.id)
        return LoanDueCharges.of(loan, schedule, rules.version.terms.charges, requested, today)
    }
}

/**
 * How far the interest and charges of loans are, always within one tenant. Its writes run with the
 * balances held.
 */
interface LoanEarningsStore {
    /** Locks the balances of [loanIds], in ascending order of their ids, and reads the loans. */
    fun lockAll(
        organisationId: UUID,
        loanIds: List<UUID>,
    ): List<LoanAccount>

    /** The running schedule of each of [loans]. */
    fun schedulesOf(loans: List<LoanAccount>): Map<UUID, List<LoanInstalment>>

    /**
     * What was approved for the application of each of [loanIds], or the principal of the loan
     * without one.
     */
    fun requested(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): Map<UUID, BigDecimal>

    /** Keeps the interest, the earnings and what is due of [loans] as they are given. */
    fun keep(
        loans: List<LoanAccount>,
        actorId: UUID,
    )

    /** Notes that the charges of the instalments of [loan] are charged up to [dueOn]. */
    fun chargedTo(
        loan: LoanAccount,
        dueOn: LocalDate,
        actorId: UUID,
    )

    /** Stops the interest of [loan] from [from], or lets it run again when that is null. */
    fun suspend(
        loan: LoanAccount,
        from: LocalDate?,
        actorId: UUID,
    )
}
