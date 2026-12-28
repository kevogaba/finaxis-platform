package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.LeavingMemberFixture
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.account.DepositPayouts
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.records.PayoutInstructionRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_REFUND
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Table
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What happens to the deposits and savings of a member who leaves or dies (#600, ADR 0068 N6,
 * N11): the exit says what it waits for, then interest is added, everything goes out and the
 * accounts close, all with the exit or not at all.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // The beans whose work one exit joins.
class DepositExitClearanceIntegrationTests(
    private val dsl: DSLContext,
    private val clearance: DepositExitClearance,
    private val holds: DepositHolds,
    private val interest: DepositInterestTask,
    private val payouts: DepositPayouts,
    private val refunds: DepositRefundService,
    private val transactionManager: PlatformTransactionManager,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)
    private val leavers = LeavingMemberFixture(context, dsl, fixture)

    /** A member with 36,500 in member deposits and 1,000 in savings, both paid in today. */
    private inner class Setting(
        tax: String? = "15",
        pack: Map<String, String> = emptyMap(),
        amount: String = "1000",
    ) {
        val society = fixture.society(interestTax = tax, unclaimed = pack)
        val member = fixture.member(society, "M-0001")
        val savings =
            fixture.openSavings(society, member).also {
                fixture.credit(society, member, CreditTarget.Account(it), amount)
            }
        val officer = fixture.officer(society.id, DepositPermissions.SAVINGS_APPROVE)

        fun contribute() = fixture.contribute(society, member, "36500")

        /** Ten days pass, and the interest of each is worked out. */
        fun tenDays() =
            (0L..9L).forEach {
                val day = society.today.plusDays(it)
                fixture.moveTo(society, day.plusDays(1))
                interest.dayLeft(society.id, day)
            }

        fun leaves(kind: MemberExitKind = MemberExitKind.VOLUNTARY) =
            leavers.leaving(society, member, kind)

        fun settle(exit: MemberExitFacts) =
            fixture.posting(society, person = officer) { clearance.settle(exit, officer) }

        fun payouts(): List<PayoutInstructionRecord> =
            dsl
                .selectFrom(PAYOUT_INSTRUCTION)
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(society.id))
                .orderBy(PAYOUT_INSTRUCTION.ID)
                .fetch()

        fun statuses(): Set<String?> =
            dsl
                .selectFrom(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
                .fetchSet(DEPOSIT_ACCOUNT.STATUS)
    }

    @Test
    fun `a leaver gets the interest of the part year and everything they saved`() {
        val at = Setting()
        at.contribute()
        at.tenDays()
        val exit = at.leaves()
        assertEquals(setOf("deposit_interest_rate_missing"), clearance.blockers(exit))
        leavers.interimRate(at.society, "10", at.society.today.plusDays(10))
        assertEquals(emptySet(), clearance.blockers(exit))

        at.settle(exit)

        // 36,500 for ten days at 10% earn 100, less 15%. 1,000 of savings at 3% earn 0.82, less
        // 0.12.
        assertEquals(setOf("1000.70", "36585.00"), at.payouts().map { it.amount.money() }.toSet())
        assertTrue(at.payouts().all { it.memberRelatedPartyId == null })
        assertEquals(setOf<String?>("CLOSED"), at.statuses())
        assertTrue(balances(at).all { it.signum() == 0 })
        val closed = audited(at, "deposit_account.close")
        assertEquals(2, closed)
        assertEquals(2, audited(at, "deposit_refund.send"))
    }

    @Test
    fun `an exit waits for everything a person still has to finish`() {
        val at = Setting(tax = null)
        val exit = at.leaves()
        assertEquals(emptySet(), clearance.blockers(exit), "a day without a night earned nothing")
        fixture.setMemberStatus(at.member, "ACTIVE")
        fixture.posting(at.society, person = at.officer) {
            holds.place(
                at.society.id,
                at.officer,
                listOf(
                    DepositPledge(
                        at.savings,
                        PledgeKind.LOAN_COLLATERAL,
                        "loan-1",
                        BigDecimal.ONE,
                    ),
                ),
            )
        }
        assertEquals(setOf("deposit_hold_active"), clearance.blockers(exit))
        at.tenDays()
        fixture.moveTo(at.society, at.society.today.plusDays(11))
        assertEquals(
            setOf(
                "deposit_hold_active",
                "deposit_interest_not_ready",
                "deposit_interest_tax_missing",
            ),
            clearance.blockers(exit),
        )
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "FROZEN")
            .where(DEPOSIT_ACCOUNT.ID.eq(at.savings))
            .execute()
        assertTrue("deposit_account_frozen" in clearance.blockers(exit))
    }

    @Test
    fun `each nominee of a dead member is paid their part`() {
        val at = Setting(amount = "1000.10")
        val exit = at.leaves(MemberExitKind.DECEASED)
        assertEquals(setOf("deposit_nominees_incomplete"), clearance.blockers(exit))
        val nominees =
            listOf("33.33", "33.33", "33.34").map { leavers.nominee(at.society, at.member, it) }
        assertEquals(emptySet(), clearance.blockers(exit))

        at.settle(exit)

        assertEquals(
            nominees.zip(listOf("333.33", "333.33", "333.44")).toMap(),
            at.payouts().associate { it.memberRelatedPartyId!! to it.amount.money() },
        )
        assertEquals(
            3,
            dsl.fetchCount(DEPOSIT_REFUND, DEPOSIT_REFUND.MEMBER_EXIT_ID.eq(exit.exitId)),
        )
    }

    @Test
    fun `a refund that never arrived is owed until it is sent once more`() {
        val at = Setting()
        val exit = at.leaves()
        at.settle(exit)
        val sent = at.payouts().single()
        val refund = dsl.fetchSingle(DEPOSIT_REFUND, DEPOSIT_REFUND.MEMBER_EXIT_ID.eq(exit.exitId))
        refused("deposits.refund_not_owed") { payAgain(at, refund.id!!) }

        fixture.posting(at.society, person = at.officer) {
            payouts.returned(
                ReturnedPayout(
                    at.society.id,
                    at.officer,
                    sent.sourceReference!!,
                    at.member,
                    at.society.branch,
                    sent.sourceJournalId!!,
                ),
            )
        }
        assertEquals("OWED", status(refund.id!!))
        assertEquals(setOf<String?>("CLOSED"), at.statuses(), "the account stays closed")
        payAgain(at, refund.id!!)

        assertEquals("SENT", status(refund.id!!))
        assertEquals(listOf("1000.00", "1000.00"), at.payouts().map { it.amount.money() })
        assertEquals(
            2,
            at
                .payouts()
                .map { it.sourceReference }
                .toSet()
                .size,
        )
        refused("deposits.refund_not_owed") { payAgain(at, refund.id!!) }
    }

    @Test
    fun `the law's days are stated from the notice, for whoever holds deposits`() {
        val at = Setting(pack = mapOf("deposit_refund_max_days" to "60"))
        val exit = at.leaves()
        assertEquals(at.society.today.plusDays(60), clearance.dueOn(exit))
        val other = fixture.member(at.society, "M-0002")
        assertNull(clearance.dueOn(leavers.leaving(at.society, other)))
        assertNull(Setting().let { clearance.dueOn(it.leaves()) }, "the pack is silent")
    }

    @Test
    fun `refunds, closures and payouts commit together or not at all`() {
        val at = Setting()
        val exit = at.leaves()
        val tables =
            mapOf<Table<*>, Condition>(
                DEPOSIT_REFUND to DEPOSIT_REFUND.ORGANISATION_ID.eq(at.society.id),
                PAYOUT_INSTRUCTION to PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(at.society.id),
                JOURNAL_ENTRY to JOURNAL_ENTRY.ORGANISATION_ID.eq(at.society.id),
                DEPOSIT_ACCOUNT to
                    DEPOSIT_ACCOUNT.ORGANISATION_ID
                        .eq(at.society.id)
                        .and(DEPOSIT_ACCOUNT.STATUS.eq("CLOSED")),
            )
        val atomicity =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                tables.map { (table, own) ->
                    AtomicityProbe(table.name) { it.fetchCount(table, own).toLong() }
                },
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            fixture.asOfficer(at.society, at.officer, at.society.branch) {
                clearance.settle(exit, at.officer)
            }
            error("the exit refuses")
        }
        at.settle(exit)
        assertEquals(setOf<String?>("CLOSED"), at.statuses())
    }

    private fun payAgain(
        at: Setting,
        refund: UUID,
    ) {
        fixture.posting(at.society, person = at.officer) {
            refunds.payAgain(DepositActor(at.officer, at.society.id), SavingsPolicy, refund)
        }
    }

    private fun status(refund: UUID) =
        dsl.fetchSingle(DEPOSIT_REFUND, DEPOSIT_REFUND.ID.eq(refund)).status

    private fun balances(at: Setting): List<BigDecimal> =
        dsl
            .selectFrom(DEPOSIT_BALANCE)
            .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(at.society.id))
            .fetch { it.ledgerBalance!! }

    private fun audited(
        at: Setting,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID.eq(at.society.id).and(AUDIT_EVENT.ACTION.eq(action)),
        )

    private fun BigDecimal?.money(): String = this!!.setScale(2).toPlainString()

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)
}
