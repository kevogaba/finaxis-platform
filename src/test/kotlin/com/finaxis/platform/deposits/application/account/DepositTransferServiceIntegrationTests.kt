package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.Table
import org.jooq.impl.DSL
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
import kotlin.test.assertTrue

/**
 * Money that moves between members' accounts (#589, ADR 0068 N8), and a withdrawal whose payout
 * came back: one posting, a movement of each account, and nothing at all when it is refused.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DepositTransferServiceIntegrationTests(
    private val dsl: DSLContext,
    private val transfers: DepositTransferService,
    private val ledger: DepositLedgerPosting,
    private val positions: DepositPositionStore,
    private val payouts: DepositPayouts,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A society with a member who has [SAVED] in savings and an empty BOSA account. */
    private inner class Setting(
        memberTransfers: Boolean? = null,
    ) {
        val society = fixture.society(memberTransfers)
        val member = fixture.member(society, "M-0001")
        val savings = funded(society, member)
        val bosa = fixture.open(society, member, BosaPolicy, society.bosa)
        val officer =
            fixture.officer(
                society.id,
                DepositPermissions.SAVINGS_TRANSFER,
                AccountingPermissions.JOURNAL_POST_INTER_BRANCH,
            )

        fun move(
            to: UUID,
            amount: String,
            policy: FamilyPolicy = SavingsPolicy,
            from: UUID = savings,
            signedBy: Set<UUID> = emptySet(),
        ): DepositTransfer =
            fixture.posting(society, person = officer) {
                transfers.transfer(
                    DepositActor(officer, society.id),
                    SavingsPolicy,
                    from,
                    RequestTransferCommand(policy, to, BigDecimal(amount), signedBy),
                )
            }
    }

    @Test
    fun `savings pay into the member's own deposits in one journal of both families`() {
        val at = Setting()

        val moved = at.move(at.bosa, "300", BosaPolicy)

        assertAmount("700", balanceOf(at.savings))
        assertAmount("300", balanceOf(at.bosa))
        assertEquals(moved.out.journalEntryId, moved.into.journalEntryId)
        val lines = linesOf(moved.out.journalEntryId)
        assertEquals(
            listOf(AccountRole.SAVINGS_DEPOSITS, AccountRole.MEMBER_DEPOSITS)
                .map {
                    at.society.tenant.accounts
                        .getValue(it)
                },
            lines.map { it.glAccountId },
        )
        assertEquals(
            listOf("S-M-0001-SAV", "D-M-0001-DEP"),
            lines.map { it.subledgerReference },
        )
    }

    @Test
    fun `nothing leaves non-withdrawable deposits, whoever asks`() {
        val at = Setting()

        refused("deposits.transfer_not_allowed") {
            fixture.posting(at.society, person = at.officer) {
                transfers.transfer(
                    DepositActor(at.officer, at.society.id),
                    BosaPolicy,
                    at.bosa,
                    RequestTransferCommand(SavingsPolicy, at.savings, BigDecimal.ONE),
                )
            }
        }
    }

    @Test
    fun `accounts of two branches get a journal each`() {
        val at = Setting(memberTransfers = true)
        fixture.linkBranches(at.society)
        val branch = fixture.branch(at.society.id, "TWO")
        val other = fixture.member(at.society, "M-0002", branch = branch)
        val theirs = fixture.openSavings(at.society, other)

        val moved = at.move(theirs, "400")

        val journals =
            listOf(moved.out, moved.into).map {
                dsl
                    .fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(it.journalEntryId))
                    .branchId
            }
        assertEquals(listOf<UUID?>(at.society.branch, branch), journals)
        assertAmount("600", balanceOf(at.savings))
        assertAmount("400", balanceOf(theirs))
    }

    @Test
    fun `another member is paid only where the pack allows it, and only into savings`() {
        refusesGift("regulatory.parameter_missing", null)
        refusesGift("deposits.member_transfer_not_allowed", false)
        val at = Setting(memberTransfers = true)
        val other = fixture.member(at.society, "M-0002")
        val theirs = fixture.open(at.society, other, BosaPolicy, at.society.bosa)
        refused("deposits.destination_invalid") { at.move(theirs, "1", BosaPolicy) }
    }

    @Test
    fun `a group gives money to another member only when enough of its signatories sign`() {
        val at = Setting(memberTransfers = true)
        val signatories = List(3) { fixture.member(at.society, "M-010$it") }
        val group = fixture.group(at.society, "M-0200", signatories)
        val theirs = funded(at.society, group)
        val (first, second) = signatories

        listOf(emptySet(), setOf(first), setOf(first, second, at.member)).forEach { signed ->
            refused("deposits.signatories_insufficient") {
                at.move(at.savings, "100", from = theirs, signedBy = signed)
            }
        }
        at.move(at.savings, "100", from = theirs, signedBy = setOf(first, second))

        assertAmount("1100", balanceOf(at.savings))
        val audited = audits(at.society)
        assertEquals(2, audited.size)
        audited.forEach { row ->
            assertEquals("HIGH", row.severity)
            val text = "${row.metadataJsonb}"
            assertTrue("$first" in text && "$second" in text)
            assertTrue("100" !in text.replace(UUIDS, ""))
        }
    }

    @Test
    fun `names nobody checked are not kept as signatories`() {
        val at = Setting()
        val stranger = uuidV7()

        at.move(at.bosa, "100", BosaPolicy, signedBy = setOf(stranger))

        audits(at.society).forEach { assertTrue("$stranger" !in "${it.metadataJsonb}") }
    }

    @Test
    fun `the money must be there, above the product's minimum`() {
        val at = Setting()
        val kept =
            fixture.product(
                at.society.tenant,
                SavingsPolicy,
                DepositProductType.ORDINARY,
                "KEEP",
            ) { it.copy(minimumBalance = BigDecimal("200")) }
        val account = funded(at.society, at.member, kept)

        refused("deposits.balance_insufficient") { at.move(at.savings, "800.01", from = account) }
        refused("deposits.amount_invalid") { at.move(at.savings, "0", from = account) }
        at.move(at.savings, "800", from = account)

        assertAmount("200", balanceOf(account))
    }

    @Test
    fun `a holiday account pays out in its months only`() {
        val at = Setting()

        fun holiday(
            code: String,
            from: Int,
            to: Int,
        ) = funded(
            at.society,
            at.member,
            fixture.product(
                at.society.tenant,
                SavingsPolicy,
                DepositProductType.HOLIDAY,
                code,
            ) { it.copy(withdrawalsFrom = from, withdrawalsTo = to) },
        )
        // The business date is in June.
        refused("deposits.not_withdrawable_now") {
            at.move(at.savings, "1", from = holiday("DEC", 11, 1))
        }
        at.move(at.savings, "1", from = holiday("JUN", 6, 7))
    }

    @Test
    fun `what the member and the account may not do is refused`() {
        val at = Setting()
        val second = fixture.openSavings(at.society, at.member)

        refused("deposits.destination_invalid") { at.move(at.savings, "1") }
        refused("deposits.destination_invalid") { at.move(uuidV7(), "1") }
        refused("deposits.destination_invalid") { at.move(at.bosa, "1") }
        // Another society's account is refused as one that does not exist.
        val foreign = Setting()
        refused("deposits.destination_invalid") { at.move(foreign.savings, "1") }
        refused("deposits.destination_invalid") { at.move(foreign.bosa, "1", BosaPolicy) }
        setStatus(second, "DORMANT")
        at.move(second, "1")
        assertEquals("DORMANT", statusOf(second), "money received does not wake an account")
        refused("deposits.account_not_open") { at.move(at.savings, "1", from = second) }
        setStatus(at.savings, "FROZEN")
        refused("deposits.account_not_open") { at.move(second, "1") }

        val leaving = Setting()
        val target = fixture.openSavings(leaving.society, leaving.member)
        fixture.setMemberStatus(leaving.member, "SUSPENDED")
        refused("deposits.member_restricted") { leaving.move(target, "1") }
    }

    @Test
    fun `an officer moves money out of their own branch only`() {
        val at = Setting()
        val branch = fixture.branch(at.society.id, "TWO")
        val officer =
            fixture.officer(
                at.society.id,
                DepositPermissions.SAVINGS_TRANSFER,
                branch = branch,
            )

        assertFailsWith<ApplicationException> {
            fixture.posting(at.society, branch, officer) {
                transfers.transfer(
                    DepositActor(officer, at.society.id),
                    SavingsPolicy,
                    at.savings,
                    RequestTransferCommand(BosaPolicy, at.bosa, BigDecimal.ONE),
                )
            }
        }
        assertAmount("$SAVED", balanceOf(at.savings))
    }

    @Test
    fun `a transfer that fails leaves nothing of itself`() {
        val at = Setting()

        fixture.asOfficer(at.society, at.officer, at.society.branch) {
            atomicity(at.society).assertRollsBackAtomically(IllegalStateException::class) {
                transfers.transfer(
                    DepositActor(at.officer, at.society.id),
                    SavingsPolicy,
                    at.savings,
                    RequestTransferCommand(BosaPolicy, at.bosa, BigDecimal.TEN),
                )
                error("injected")
            }
        }
        assertAmount("$SAVED", balanceOf(at.savings))
    }

    @Test
    fun `a payout that came back puts the money in the account again, once`() {
        val at = Setting()
        val journal = withdraw(at, "400")
        assertAmount("600", balanceOf(at.savings))
        val reverser = fixture.officer(at.society.id, "journal.reverse")
        val returned =
            ReturnedPayout(
                at.society.id,
                reverser,
                "withdrawal-1",
                at.member,
                at.society.branch,
                journal,
            )

        fixture.posting(at.society, person = reverser) { payouts.returned(returned) }

        assertAmount("1000", balanceOf(at.savings))
        refused("deposits.movement_already_reversed") {
            fixture.posting(at.society, person = reverser) { payouts.returned(returned) }
        }
    }

    /** A withdrawal as #595 will post it, whose money waits in payouts clearing. */
    private fun withdraw(
        at: Setting,
        amount: String,
    ): UUID =
        fixture.posting(at.society) {
            val account = checkNotNull(positions.lockAccount(at.society.id, at.savings))
            val journal =
                ledger
                    .post(
                        DepositPosting(
                            account,
                            DepositPostingEvent.SAVINGS_WITHDRAWAL,
                            BigDecimal(amount),
                            "withdrawal-1",
                            at.society.tenant.mappingSetId,
                            at.society.cashier,
                        ),
                    ).journalEntryId
            positions.apply(
                account,
                NewDepositMovement(
                    DepositMovementType.WITHDRAWAL,
                    BigDecimal(amount).negate(),
                    at.society.today,
                    "withdrawal-1",
                    journal,
                    at.society.cashier,
                ),
            )
            journal
        }

    private fun refusesGift(
        code: String,
        allowed: Boolean?,
    ) {
        val at = Setting(allowed)
        val theirs = fixture.openSavings(at.society, fixture.member(at.society, "M-0002"))
        refused(code) { at.move(theirs, "1") }
    }

    private fun funded(
        society: Society,
        member: UUID,
        product: UUID = society.savings,
    ): UUID =
        fixture.openSavings(society, member, product).also {
            fixture.credit(society, member, CreditTarget.Account(it), "$SAVED")
        }

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun linesOf(journal: UUID) =
        dsl
            .selectFrom(JOURNAL_LINE)
            .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
            .orderBy(JOURNAL_LINE.LINE_NUMBER)
            .fetch()

    private fun audits(society: Society) =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
            .and(AUDIT_EVENT.ACTION.eq("deposit_movement.transfer"))
            .fetch()

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf<Table<*>>(JOURNAL_ENTRY, DEPOSIT_MOVEMENT, AUDIT_EVENT).map { table ->
                AtomicityProbe(table.name) {
                    val ours =
                        if (table == AUDIT_EVENT) {
                            AUDIT_EVENT.ACTION.eq("deposit_movement.transfer")
                        } else {
                            DSL.noCondition()
                        }
                    val organisation =
                        checkNotNull(table.field("organisation_id", UUID::class.java))
                    it.fetchCount(table, organisation.eq(society.id).and(ours)).toLong()
                }
            },
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun setStatus(
        account: UUID,
        status: String,
    ) {
        val since =
            if (status == "DORMANT") {
                DEPOSIT_ACCOUNT.OPENED_ON
            } else {
                DSL.castNull(DEPOSIT_ACCOUNT.DORMANT_SINCE)
            }
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, status)
            .set(DEPOSIT_ACCOUNT.DORMANT_SINCE, since)
            .where(DEPOSIT_ACCOUNT.ID.eq(account))
            .execute()
    }

    private fun statusOf(account: UUID): String =
        dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.ID.eq(account)).status!!

    private fun balanceOf(account: UUID): BigDecimal =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private companion object {
        const val SAVED = 1000
        val UUIDS = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|\\d{4}-\\d{2}-\\d{2}")
    }
}
