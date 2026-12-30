package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.ProductInForce
import com.finaxis.platform.deposits.domain.ContributionTerms
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.MonthlyAmount
import com.finaxis.platform.deposits.domain.duesOn
import com.finaxis.platform.member.AdmittedMember
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/**
 * What a member can pay into their deposits (#589, ADR 0068 N4). An account is named by its id. A
 * product a member has one account of is offered before they have it, under the product's id, and
 * the first payment opens the account.
 *
 * What the by-laws ask is asked once: of the member's oldest monthly account, or of the society's
 * oldest such product while they have none. Another one is asked only what the member agreed to.
 */
@Component
class DepositDues(
    private val admitted: AdmittedMembers,
    private val deposits: MemberDepositReader,
    private val versions: DepositProductVersionStore,
    private val society: SocietyPolicy,
) {
    /** The obligations of the member of [query]; none once they are leaving. */
    fun of(query: ObligationQuery): List<Obligation> {
        val member =
            admitted.find(query.organisationId, setOf(query.memberId)).singleOrNull()
                ?: return emptyList()
        val sold =
            versions
                .allInForce(query.organisationId, query.on)
                .associateBy { it.version.depositProductId }
        val held = deposits.of(query.organisationId, query.memberId)
        val payable =
            held.filter {
                it.account.status != DepositAccountStatus.CLOSED &&
                    !it.account.termRunning &&
                    it.account.depositProductId in sold
            }
        val had = held.map { it.account.depositProductId }.toSet()
        val offered =
            sold.values.filter {
                FamilyPolicy.of(it.version.family).oneAccountEach &&
                    it.version.depositProductId !in had
            }
        val asked =
            payable.firstOrNull { it.isMonthly() }?.account?.id
                ?: offered.firstOrNull { it.isMonthly() }?.version?.depositProductId
        val least = asked?.let { leastAsked(query) }.orEmpty()
        return payable.map {
            val id = it.account.id
            val product = sold.getValue(it.account.depositProductId)
            if (it.isMonthly()) {
                monthly(query.on, id, it, terms(member, product, least.takeIf { id == asked }, it))
            } else {
                open(id, it.account.branchId)
            }
        } +
            offered.map {
                val id = it.version.depositProductId
                val branch = member.homeBranchId
                val asks = terms(member, it, least.takeIf { id == asked }, null)
                open(id, branch).owing(asks, query.on, BigDecimal.ZERO)
            }
    }

    /** The member's oldest ordinary savings account that is open, or null (N3). */
    fun excessTarget(query: ObligationQuery): Obligation? =
        savingsOf(query.organisationId, query.memberId, query.on)?.let { open(it.id, it.branchId) }

    /** The account of [memberId] that money for their savings goes to on [on], or null. */
    fun savingsOf(
        organisationId: UUID,
        memberId: UUID,
        on: LocalDate,
    ): DepositAccount? {
        val sold =
            versions
                .allInForce(organisationId, on)
                .map { it.version.depositProductId }
                .toSet()
        return deposits
            .of(organisationId, memberId)
            .map { it.account }
            .firstOrNull {
                it.productType == DepositProductType.ORDINARY &&
                    it.status == DepositAccountStatus.OPEN &&
                    it.depositProductId in sold
            }
    }

    private fun monthly(
        on: LocalDate,
        id: UUID,
        deposit: MemberDeposit,
        terms: ContributionTerms,
    ) = open(id, deposit.account.branchId).owing(terms, on, deposit.contributed)

    private fun terms(
        member: AdmittedMember,
        product: ProductInForce,
        least: List<MonthlyAmount>?,
        deposit: MemberDeposit?,
    ) = ContributionTerms(
        firstMonth =
            maxOf(firstFullMonth(member.admittedOn), firstFullMonth(product.firstTermsFrom)),
        agreed = deposit?.agreed.orEmpty(),
        leastAsked = least.orEmpty(),
    )

    private fun leastAsked(query: ObligationQuery): List<MonthlyAmount> =
        society.minimumMonthlyDeposits(query.organisationId, query.on).map {
            MonthlyAmount(it.from, it.money?.amount ?: BigDecimal.ZERO)
        }

    private fun Obligation.owing(
        terms: ContributionTerms,
        on: LocalDate,
        paid: BigDecimal,
    ): Obligation {
        val dues = terms.duesOn(on, paid)
        return copy(due = dues.due, expected = dues.expected, dueSince = dues.dueSince)
    }

    private fun MemberDeposit.isMonthly() = FamilyPolicy.of(account.family).askedMonthly

    private fun ProductInForce.isMonthly() = FamilyPolicy.of(version.family).askedMonthly

    /** An account that takes money although none is due. */
    private fun open(
        id: UUID,
        branchId: UUID,
    ) = Obligation(
        reference = id.toString(),
        branchId = branchId,
        due = BigDecimal.ZERO,
        expected = BigDecimal.ZERO,
        dueSince = null,
        accepts = null,
    )

    private fun firstFullMonth(date: LocalDate): YearMonth =
        YearMonth.from(date).let { if (date.dayOfMonth == 1) it else it.plusMonths(1) }
}
