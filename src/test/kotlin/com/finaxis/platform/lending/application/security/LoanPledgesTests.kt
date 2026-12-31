package com.finaxis.platform.lending.application.security

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.DepositPosition
import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.deposits.MemberDepositPositions
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.PledgedDeposit
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/** Which of a member's accounts are pledged, and for how much (#613, ADR 0069 N11). */
class LoanPledgesTests {
    private val loan = PledgedLoan(uuidV7(), uuidV7(), uuidV7(), "KES")
    private val society = Society()
    private val standing = Standing(loan.memberId)
    private val pledges = LoanPledges(society, society, standing)

    @Test
    fun `what a loan needs is rounded up to the minor unit`() {
        mapOf(
            ("1000" to "33.333") to "333.33",
            ("1000.01" to "33.333") to "333.34",
            ("50000" to "100") to "50000.00",
            ("0" to "100") to "0.00",
        ).forEach { (asked, expected) ->
            val (principal, percent) = asked
            val cover = LoanPledges.coverOf(BigDecimal(principal), BigDecimal(percent), "KES")
            assertEquals(BigDecimal(expected), cover)
        }
        assertEquals(
            BigDecimal("334"),
            LoanPledges.coverOf(BigDecimal("1000"), BigDecimal("33.333"), "UGX"),
        )
    }

    @Test
    fun `deposits are pledged before savings and freed after them`() {
        val deposits = society.account("300", bosa = true)
        val savings = society.account("500")
        val more = society.account("500")

        assertEquals(BigDecimal("1300"), pledges.reachable(loan))
        assertMissing("0", "900")
        assertEquals(listOf("300", "500", "100"), listOf(deposits, savings, more).pledged())

        // A larger pledge takes the place of the one there is; the others stay as they are.
        assertMissing("0", "1000")
        assertEquals(listOf("300", "500", "200"), listOf(deposits, savings, more).pledged())
        assertMissing("0", "950")
        assertEquals(listOf("300", "500", "200"), listOf(deposits, savings, more).pledged())

        pledges.lowerTo(loan, BigDecimal("400"), ACTOR)
        assertEquals(listOf("300", "100", "0"), listOf(deposits, savings, more).pledged())
        pledges.lowerTo(loan, BigDecimal("400"), ACTOR)
        assertEquals(listOf("300", "100", "0"), listOf(deposits, savings, more).pledged())
        pledges.lowerTo(loan, BigDecimal.ZERO, ACTOR)
        assertEquals(listOf("0", "0", "0"), listOf(deposits, savings, more).pledged())
    }

    @Test
    fun `what is not free backs nothing and is told as missing`() {
        val savings = society.account("500")
        val frozen = society.account("500", open = false)
        val foreign = society.account("500", currency = "USD")
        society.place(
            loan.organisationId,
            ACTOR,
            listOf(DepositPledge(savings, PledgeKind.LOAN_COLLATERAL, "other", BigDecimal("450"))),
        )

        assertEquals(BigDecimal("50"), pledges.reachable(loan))
        assertMissing("150", "200")
        assertEquals(listOf("500", "0", "0"), listOf(savings, frozen, foreign).pledged())
    }

    @Test
    fun `nothing more is pledged of a member who is leaving`() {
        val savings = society.account("500")
        standing.status = MemberStandingStatus.EXITING

        assertMissing("200", "200")
        assertEquals(listOf("0"), listOf(savings).pledged())
    }

    private fun assertMissing(
        expected: String,
        wanted: String,
    ) {
        val missing = pledges.raiseTo(loan, BigDecimal(wanted), ACTOR)
        assertEquals(0, BigDecimal(expected).compareTo(missing), "$missing")
    }

    /** Everything that is pledged of each account. */
    private fun List<UUID>.pledged(): List<String> =
        map { account ->
            society.held(account).sumOf { it.amount }.toPlainString()
        }

    /** The member's accounts and pledges in memory, as strict as the ones of `deposits`. */
    private class Society :
        DepositPositions,
        DepositHolds {
        private val accounts = mutableListOf<Pair<DepositPosition, Boolean>>()
        private val holds = mutableListOf<DepositPledge>()

        fun account(
            balance: String,
            bosa: Boolean = false,
            open: Boolean = true,
            currency: String = "KES",
        ): UUID {
            val amount = BigDecimal(balance)
            val account =
                DepositPosition(
                    depositAccountId = uuidV7(),
                    depositProductId = uuidV7(),
                    branchId = uuidV7(),
                    currencyCode = currency,
                    open = open,
                    balance = amount,
                    available = amount,
                    pledges = emptyList(),
                )
            accounts += account to bosa
            return account.depositAccountId
        }

        fun held(account: UUID): List<DepositPledge> =
            holds.filter { it.depositAccountId == account }

        override fun of(
            organisationId: UUID,
            memberId: UUID,
        ): MemberDepositPositions {
            val (bosa, savings) = accounts.partition { it.second }
            return MemberDepositPositions(
                bosa.map { now(it.first) },
                savings.map { now(it.first) },
            )
        }

        private fun now(account: DepositPosition): DepositPosition {
            val held = held(account.depositAccountId)
            return account.copy(
                available = account.balance - held.sumOf { it.amount },
                pledges = held.map { PledgedDeposit(it.kind, it.obligationReference, it.amount) },
            )
        }

        override fun place(
            organisationId: UUID,
            actorId: UUID,
            pledges: List<DepositPledge>,
        ): List<UUID> {
            pledges.forEach { pledge ->
                check(holds.none { it.obligationReference == pledge.obligationReference })
                val account =
                    accounts.map { it.first }.single {
                        it.depositAccountId == pledge.depositAccountId
                    }
                check(account.open && now(account).available >= pledge.amount)
                holds += pledge
            }
            return pledges.map { uuidV7() }
        }

        val locked = mutableListOf<UUID>()

        override fun lockAccounts(
            organisationId: UUID,
            depositAccountIds: Set<UUID>,
        ) {
            locked += depositAccountIds
        }

        override fun lower(
            organisationId: UUID,
            actorId: UUID,
            kind: PledgeKind,
            obligationReference: String,
            remaining: BigDecimal,
        ) {
            val hold = holds.single { it.obligationReference == obligationReference }
            check(remaining < hold.amount && hold.depositAccountId in locked)
            holds -= hold
            if (remaining.signum() > 0) holds += hold.copy(amount = remaining)
        }
    }

    /** A member in good order but for [status]. */
    private class Standing(
        private val member: UUID,
    ) : MemberStandings {
        var status = MemberStandingStatus.ACTIVE

        override fun of(
            organisationId: UUID,
            memberId: UUID,
        ): MemberStanding = MemberStanding(member, status, true, null, emptySet(), null)

        override fun lockForAct(
            organisationId: UUID,
            memberId: UUID,
        ): MemberStanding = of(organisationId, memberId)
    }

    private companion object {
        val ACTOR: UUID = uuidV7()
    }
}
