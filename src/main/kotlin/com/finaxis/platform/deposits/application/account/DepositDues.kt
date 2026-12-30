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

/** An admitted member who has not paid for every month before this one. */
data class ContributionArrears(
    val member: AdmittedMember,
    /** What is missing of earlier months. */
    val overdue: BigDecimal,
    /** [overdue] and what this month asks for. */
    val expected: BigDecimal,
    /** The first day of the oldest month not paid in full. */
    val since: LocalDate,
) {
    /** The member behind. */
    val memberId: UUID
        get() = member.memberId

    /** The number they are known by. */
    val memberNumber: String
        get() = member.memberNumber

    /** The branch they belong to. */
    val homeBranchId: UUID
        get() = member.homeBranchId

    override fun toString(): String = "ContributionArrears(member=${member.memberId})"
}

/** What a society sells on a date and the least its by-laws ask, read once for many members. */
private class Asking(
    val on: LocalDate,
    val sold: Map<UUID, ProductInForce>,
    leastAsked: () -> List<MonthlyAmount>,
) {
    val least: List<MonthlyAmount> by lazy(leastAsked)
}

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
        val held = deposits.of(query.organisationId, query.memberId)
        return obligations(member, held, asking(query.organisationId, query.on))
    }

    /** Those of [members] who owe for a month before the one of [on], in the order given (N4). */
    fun behind(
        organisationId: UUID,
        members: List<AdmittedMember>,
        on: LocalDate,
    ): List<ContributionArrears> {
        if (members.isEmpty()) return emptyList()
        val asking = asking(organisationId, on)
        if (asking.sold.values.none { it.isMonthly() }) return emptyList()
        val held = deposits.ofEach(organisationId, members.map { it.memberId }.toSet())
        return members.mapNotNull { member ->
            val owed = obligations(member, held[member.memberId].orEmpty(), asking)
            owed.mapNotNull { it.dueSince }.minOrNull()?.let { since ->
                ContributionArrears(
                    member,
                    owed.sumOf { it.due },
                    owed.sumOf { it.expected },
                    since,
                )
            }
        }
    }

    private fun asking(
        organisationId: UUID,
        on: LocalDate,
    ) = Asking(
        on,
        versions.allInForce(organisationId, on).associateBy { it.version.depositProductId },
    ) { leastAsked(organisationId, on) }

    private fun obligations(
        member: AdmittedMember,
        held: List<MemberDeposit>,
        asking: Asking,
    ): List<Obligation> {
        val sold = asking.sold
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
        val least = asked?.let { asking.least }.orEmpty()
        return payable.map {
            val id = it.account.id
            val product = sold.getValue(it.account.depositProductId)
            if (it.isMonthly()) {
                monthly(asking.on, it, terms(member, product, least.takeIf { id == asked }, it))
            } else {
                open(it.account)
            }
        } +
            offered.map {
                val id = it.version.depositProductId
                val branch = member.homeBranchId
                val asks = terms(member, it, least.takeIf { id == asked }, null)
                open(id, branch, it.productName).owing(asks, asking.on, BigDecimal.ZERO)
            }
    }

    /** The member's oldest ordinary savings account that is open, or null (N3). */
    fun excessTarget(query: ObligationQuery): Obligation? =
        savingsOf(query.organisationId, query.memberId, query.on)?.let(::open)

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
        deposit: MemberDeposit,
        terms: ContributionTerms,
    ) = open(deposit.account).owing(terms, on, deposit.contributed)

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

    private fun leastAsked(
        organisationId: UUID,
        on: LocalDate,
    ): List<MonthlyAmount> =
        society.minimumMonthlyDeposits(organisationId, on).map {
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

    /** An account that takes money although none is due, named by its product and number. */
    private fun open(account: DepositAccount) =
        open(account.id, account.branchId, "${account.productName}, ${account.accountNumber}")

    private fun open(
        id: UUID,
        branchId: UUID,
        name: String,
    ) = Obligation(
        reference = id.toString(),
        branchId = branchId,
        due = BigDecimal.ZERO,
        expected = BigDecimal.ZERO,
        dueSince = null,
        accepts = null,
        name = name,
    )

    private fun firstFullMonth(date: LocalDate): YearMonth =
        YearMonth.from(date).let { if (date.dayOfMonth == 1) it else it.plusMonths(1) }
}
