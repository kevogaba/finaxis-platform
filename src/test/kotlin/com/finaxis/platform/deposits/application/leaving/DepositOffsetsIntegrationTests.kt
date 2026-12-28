package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositOffsetDivision
import com.finaxis.platform.deposits.DepositOffsetRequest
import com.finaxis.platform.deposits.DepositOffsetResult
import com.finaxis.platform.deposits.DepositOffsets
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Loans paid from members' deposits and savings (#600, ADR 0068 N11): two officers, a notice the
 * law sets, one posting for each part of the loan, and the pledge freed by what was paid.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositOffsetsIntegrationTests(
    private val dsl: DSLContext,
    private val offsets: DepositOffsets,
    private val holds: DepositHolds,
    private val transactionManager: PlatformTransactionManager,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A member with 1,000 in savings, under a law of [notice] days. */
    private inner class Setting(
        notice: String? = "14",
    ) {
        val society =
            fixture.society(
                unclaimed = notice?.let { mapOf("deposit_offset_notice_days" to it) }.orEmpty(),
            )
        val member = fixture.member(society, "M-0001")
        val savings =
            fixture.openSavings(society, member).also {
                fixture.credit(society, member, CreditTarget.Account(it), "1000")
            }
        val asker = fixture.officer(society.id, *OFFSET)
        val checker = fixture.officer(society.id, *OFFSET)

        fun pledge(
            amount: String,
            loan: String,
        ) = fixture.posting(society, person = asker) {
            val pledge =
                DepositPledge(savings, PledgeKind.LOAN_COLLATERAL, loan, BigDecimal(amount))
            holds.place(society.id, asker, listOf(pledge))
        }

        fun ask(
            amount: String,
            account: UUID = savings,
            told: LocalDate = society.today,
            by: UUID = asker,
            loan: String = LOAN,
        ): UUID =
            fixture.posting(society, person = by) {
                offsets.request(
                    DepositOffsetRequest(
                        society.id,
                        by,
                        account,
                        loan,
                        BigDecimal(amount),
                        told,
                        REASON,
                    ),
                )
            }

        fun approve(
            offset: UUID,
            parts: List<String>,
            by: UUID = checker,
            loanBranch: UUID = society.branch,
        ): DepositOffsetResult =
            fixture.posting(society, person = by) { decide(offset, parts, by, loanBranch) }

        fun decide(
            offset: UUID,
            parts: List<String>,
            by: UUID = checker,
            loanBranch: UUID = society.branch,
        ): DepositOffsetResult {
            val (principal, interest, fees) = parts.map(::BigDecimal)
            return offsets.approve(
                society.id,
                by,
                offset,
                DepositOffsetDivision(principal, interest, fees, loanBranch),
            )
        }

        fun balance(account: UUID = savings): String =
            dsl
                .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
                .ledgerBalance!!
                .plain()

        fun hold(loan: String) =
            dsl.fetchSingle(
                DEPOSIT_HOLD,
                DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID
                    .eq(savings)
                    .and(DEPOSIT_HOLD.OBLIGATION_REFERENCE.eq(loan)),
            )
    }

    @Test
    fun `a loan is paid from what was pledged for it once the notice has run out`() {
        val at = Setting()
        at.pledge("700", LOAN)
        at.pledge("200", "loan-2")
        refused("deposits.balance_insufficient") { at.ask("800.01") }
        val offset = at.ask("500")
        refused("deposits.offset_already_requested") { at.ask("1") }

        val parts = listOf("400", "75", "25")
        refused("deposits.offset_notice_running") { at.approve(offset, parts) }
        fixture.moveTo(at.society, at.society.today.plusDays(14))
        refused("deposits.offset_invalid") { at.approve(offset, listOf("400", "75", "24")) }
        refused("deposits.offset_invalid") { at.approve(offset, listOf("600", "-100", "0")) }
        refused("deposits.offset_self_decision") { at.approve(offset, parts, at.asker) }
        assertEquals("1000", at.balance())
        val paid = at.approve(offset, parts)

        assertEquals(3, paid.receipts.size)
        assertEquals("500", at.balance())
        assertEquals("ACTIVE" to "200", at.hold(LOAN).let { it.status to it.amount!!.plain() })
        assertEquals("200", at.hold("loan-2").amount!!.plain())
        refused("deposits.offset_not_pending") { at.approve(offset, parts) }

        // Told two weeks ago; what is left of the pledge ends with it.
        val last = at.ask("250", told = at.society.today)
        assertEquals(1, at.approve(last, listOf("250", "0", "0")).receipts.size)
        assertEquals("OFFSET", at.hold(LOAN).status)
        assertEquals("250", at.balance())
        assertAudits(at)
    }

    @Test
    fun `member deposits pay a loan kept in another branch`() {
        val at = Setting("0")
        fixture.linkBranches(at.society)
        fixture.grant(at.society.id, at.checker, "journal.post_inter_branch")
        val elsewhere = fixture.branch(at.society.id, "TWO")
        fixture.contribute(at.society, at.member, "5000")
        val deposits =
            dsl
                .fetchSingle(
                    DEPOSIT_ACCOUNT,
                    DEPOSIT_ACCOUNT.MEMBER_ID
                        .eq(at.member)
                        .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(at.society.bosa)),
                ).id!!

        val offset = at.ask("5000", deposits)
        at.approve(offset, listOf("4000", "1000", "0"), loanBranch = elsewhere)

        assertEquals("0", at.balance(deposits))
        val row = dsl.fetchSingle(DEPOSIT_OFFSET, DEPOSIT_OFFSET.ID.eq(offset))
        assertEquals(
            listOf<Any?>("APPROVED", at.asker, at.checker, false),
            listOf(row.status, row.requestedBy, row.decidedBy, row.selfApproved),
        )
        val branches =
            dsl
                .selectDistinct(JOURNAL_ENTRY.BRANCH_ID)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(at.society.id))
                .fetchSet(JOURNAL_ENTRY.BRANCH_ID)
        assertEquals(setOf<UUID?>(at.society.branch, elsewhere), branches)
    }

    @Test
    fun `the person who asked approves only where the society allows it`() {
        val at = Setting("0")
        fixture.products.switchSecondPerson(
            at.society.tenant,
            false,
            "require_maker_checker_for_deposit_offsets",
        )
        val offset = at.ask("10")
        at.approve(offset, listOf("10", "0", "0"), at.asker)

        val row = dsl.fetchSingle(DEPOSIT_OFFSET, DEPOSIT_OFFSET.ID.eq(offset))
        assertEquals(true, row.selfApproved)
    }

    @Test
    fun `nothing is asked of an account that may not pay`() {
        val at = Setting()
        refused("deposits.hold_account_unknown") { at.ask("1", uuidV7()) }
        refused("deposits.hold_account_unknown") { at.ask("1", Setting().savings) }
        listOf("0", "-1", "1.001").forEach { refused("deposits.offset_invalid") { at.ask(it) } }
        refused("deposits.offset_invalid") {
            at.ask("1", told = at.society.today.plusDays(1))
        }
        refused("deposits.offset_invalid") { at.ask("1", loan = " ") }
        val elsewhere = fixture.branch(at.society.id, "TWO")
        val local = fixture.officer(at.society.id, *OFFSET, branch = elsewhere)
        assertFailsWith<ForbiddenOperationException> { at.ask("1", by = local) }
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "FROZEN")
            .where(DEPOSIT_ACCOUNT.ID.eq(at.savings))
            .execute()
        refused("deposits.offset_account_not_ready") { at.ask("1") }
    }

    @Test
    fun `no offset is approved while the pack states no notice`() {
        val at = Setting(null)
        val offset = at.ask("1")
        refused("regulatory.parameter_missing") { at.approve(offset, listOf("1", "0", "0")) }
    }

    @Test
    fun `an approval pays every part or none`() {
        val at = Setting("0")
        val offset = at.ask("30")
        val parts = listOf("10", "10", "10")
        val id = at.society.id
        val atomicity =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    AtomicityProbe("deposit_offset approved") {
                        val approved = DEPOSIT_OFFSET.STATUS.eq("APPROVED")
                        it
                            .fetchCount(
                                DEPOSIT_OFFSET,
                                DEPOSIT_OFFSET.ORGANISATION_ID.eq(id).and(approved),
                            ).toLong()
                    },
                    AtomicityProbe("deposit_movement") {
                        val own = DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(id)
                        it.fetchCount(DEPOSIT_MOVEMENT, own).toLong()
                    },
                    AtomicityProbe("journal_entry") {
                        val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(id)
                        it.fetchCount(JOURNAL_ENTRY, own).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            fixture.asOfficer(at.society, at.checker, at.society.branch) {
                at.decide(offset, parts)
            }
            error("the loan refuses")
        }
        at.approve(offset, parts)
        assertEquals("970", at.balance())
    }

    private fun assertAudits(at: Setting) {
        val audits =
            dsl.fetch(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(at.society.id)
                    .and(AUDIT_EVENT.ACTION.startsWith("deposit_offset.")),
            )
        assertEquals(1, audits.count { it.outcome == "DENIED" })
        val approved = audits.filter { it.action == "deposit_offset.approve" }
        assertEquals(2, approved.count { it.outcome == "SUCCESS" })
        audits.forEach { row ->
            val text = "${row.reason} ${row.metadataJsonb}".replace(UUIDS, "")
            assertTrue(listOf("500", "250", LOAN, REASON).none { it in text }, text)
        }
    }

    private fun BigDecimal.plain(): String = stripTrailingZeros().toPlainString()

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private companion object {
        const val LOAN = "loan-1"
        const val REASON = "Arrears of three months"
        val OFFSET =
            arrayOf(DepositPermissions.BOSA_DEPOSIT_OFFSET, DepositPermissions.SAVINGS_OFFSET)
        val UUIDS = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
