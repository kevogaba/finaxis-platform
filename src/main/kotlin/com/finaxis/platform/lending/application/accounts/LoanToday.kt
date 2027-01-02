package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A loan as it is on the business date, whether or not the daily run has reached it. */
data class LoanAsOfToday(
    /** The loan with the interest of every day before today, and its penalties looked at. */
    val earned: LoanAccount,
    /** The charges that fell due and are not on it yet. */
    val charges: List<DueLoanCharge>,
    /** The penalties that it costs and are not on it yet. */
    val penalties: List<LoanPenalty>,
    val today: LocalDate,
) {
    /** The loan with those too: what the member owes. */
    val loan: LoanAccount
        get() {
            val position = earned.position
            val owed =
                (charges + penalties).fold(position.owed) { owed, due -> owed + due.parts }
            return earned.copy(position = position.copy(owed = owed))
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

    /**
     * What [loan] costs for being late up to and with [today], and the loan as having been looked
     * at until then. [charged] is what each instalment already cost, by its due date.
     */
    fun penalise(
        loan: LoanAccount,
        schedule: List<LoanInstalment>,
        charged: Map<LocalDate, BigDecimal>,
        today: LocalDate,
    ): Pair<LoanAccount, List<LoanPenalty>> {
        val rule = version.terms.penalty
        val earnings = loan.position.earnings
        if (rule == null || earnings.penalisedTo == today) return loan to emptyList()
        val limit = earnings.delinquency?.takeIf { delinquency.value.capped }
        val penalties =
            LoanPenalties.of(loan, PenaltyBasis(schedule, rule, charged, limit), today)
        val after =
            earnings.copy(
                penalisedTo = today,
                delinquency = earnings.delinquency?.with(penalties),
            )
        return loan.copy(position = loan.position.copy(earnings = after)) to penalties
    }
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
        if (loan.status != LoanStatus.ACTIVE) return asItIs(loan, today)
        val rules = rulesOf(loan.organisationId, loan.productVersionId, today)
        val schedule = loans.runningSchedule(loan)
        val charges = chargesOf(loan, rules, schedule, today)
        val basis = rules.basisOf(schedule, charges)
        val earned = LoanAccrual.through(loan, basis, today.minusDays(1))
        val charged =
            if (rules.version.terms.penalty
                    ?.maximum == null
            ) {
                emptyMap()
            } else {
                earnings.penalised(loan.organisationId, setOf(loan.id))[loan.id].orEmpty()
            }
        val (seen, penalties) = rules.penalise(earned, schedule, charged, today)
        return LoanAsOfToday(seen, charges, penalties, today)
    }

    private fun asItIs(
        loan: LoanAccount,
        today: LocalDate,
    ) = LoanAsOfToday(loan, emptyList(), emptyList(), today)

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

    /** The schedule that each of [loans] was running on when it was read. */
    fun schedulesOf(loans: List<LoanAccount>): Map<UUID, List<LoanInstalment>>

    /**
     * What was approved for the application of each of [loanIds], or the principal of the loan
     * without one.
     */
    fun requested(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): Map<UUID, BigDecimal>

    /** The penalties that each of [loanIds] was ever charged, by the due date they are for. */
    fun penalised(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): Map<UUID, Map<LocalDate, BigDecimal>>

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
