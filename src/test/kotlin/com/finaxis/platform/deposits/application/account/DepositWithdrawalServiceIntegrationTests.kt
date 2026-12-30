package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.query.WithdrawalOutlook
import com.finaxis.platform.deposits.application.query.WithdrawalOutlookService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.deposits.domain.WithdrawalStatus
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Members take out their savings (#595, ADR 0068 N8): the money, the journal and the payout come
 * together, only what the member, the account, the product and the by-laws allow is paid, and what
 * did not arrive is in the account again.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DepositWithdrawalServiceIntegrationTests(
    private val dsl: DSLContext,
    private val withdrawals: DepositWithdrawalService,
    private val holds: DepositHolds,
    private val payouts: DepositPayouts,
    private val outlooks: WithdrawalOutlookService,
    private val transactionManager: PlatformTransactionManager,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A society with a member who has 1,000 in savings, and an officer who pays them. */
    private inner class Setting(
        bylaws: Map<String, Any> = emptyMap(),
    ) {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val officer = fixture.officer(society.id, DepositPermissions.SAVINGS_WITHDRAW)

        init {
            fixture.products.approveBylaws(society.tenant, monthly = null, more = bylaws)
        }

        val savings = funded()

        fun funded(
            of: UUID = member,
            product: UUID = society.savings,
        ): UUID =
            fixture.openSavings(society, of, product).also {
                fixture.credit(society, of, CreditTarget.Account(it), "1000")
            }

        fun product(
            type: DepositProductType = DepositProductType.ORDINARY,
            change: (DepositTerms) -> DepositTerms,
        ): UUID = fixture.product(society.tenant, SavingsPolicy, type, "OTHER", change)

        fun withdraw(
            amount: String,
            from: UUID = savings,
            command: PayWithdrawalCommand = PayWithdrawalCommand(PayoutChannel.CASH),
            policy: FamilyPolicy = SavingsPolicy,
            person: UUID = officer,
        ): SavingsWithdrawal =
            fixture.posting(society, person = person) {
                withdrawals.withdraw(
                    DepositActor(person, society.id),
                    policy,
                    from,
                    BigDecimal(amount),
                    command,
                )
            }

        fun outlook(
            of: UUID = savings,
            policy: FamilyPolicy = SavingsPolicy,
        ): WithdrawalOutlook = outlooks.of(DepositActor(officer, society.id), policy, of)

        fun notice(
            amount: String,
            policy: FamilyPolicy = SavingsPolicy,
            of: UUID = savings,
        ): SavingsWithdrawal =
            fixture.asOfficer(society, officer, society.branch) {
                withdrawals.giveNotice(
                    DepositActor(officer, society.id),
                    policy,
                    of,
                    BigDecimal(amount),
                )
            }

        fun pay(notice: SavingsWithdrawal): SavingsWithdrawal =
            fixture.posting(society, person = officer) {
                withdrawals.payNotice(
                    DepositActor(officer, society.id),
                    SavingsPolicy,
                    notice.id,
                    PayWithdrawalCommand(PayoutChannel.CASH),
                )
            }
    }

    @Test
    fun `the money leaves the account and is owed to the member in one act`() {
        val at = Setting()

        val paid = at.withdraw("400")

        assertAmount("600", balanceOf(at.savings))
        assertEquals(WithdrawalStatus.POSTED, paid.status)
        val payment = checkNotNull(paid.payment)
        val movement =
            dsl.fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.ID.eq(payment.movementId))
        assertEquals("WITHDRAWAL", movement.movementType)
        assertAmount("-400", movement.amount!!)
        assertEquals(
            listOf(AccountRole.SAVINGS_DEPOSITS, AccountRole.PAYOUTS_CLEARING)
                .map {
                    at.society.tenant.accounts
                        .getValue(it)
                },
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(movement.journalEntryId))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch { it.glAccountId },
        )
        val payout =
            dsl.fetchSingle(PAYOUT_INSTRUCTION, PAYOUT_INSTRUCTION.ID.eq(payment.payoutId))
        assertEquals("PENDING", payout.status)
        assertEquals("CASH", payout.channel)
        assertTrue(payout.tellerDecides!!, "a teller's own limit decides on savings in cash")
        assertAmount("400", payout.amount!!)
        assertEquals(movement.journalEntryId, payout.sourceJournalId)
    }

    @Test
    fun `money that is held stays`() {
        val at = Setting()
        fixture.posting(at.society) {
            holds.place(
                at.society.id,
                at.society.cashier,
                listOf(
                    DepositPledge(
                        at.savings,
                        PledgeKind.LOAN_COLLATERAL,
                        "loan-1",
                        BigDecimal("700"),
                    ),
                ),
            )
        }

        refused("deposits.balance_insufficient") { at.withdraw("300.01") }
        at.withdraw("300")

        assertAmount("700", balanceOf(at.savings))
    }

    @Test
    fun `non-withdrawable deposits are neither paid out nor announced`() {
        val at = Setting(NOTICE)
        val bosa = fixture.open(at.society, at.member, BosaPolicy, at.society.bosa)
        fixture.credit(at.society, at.member, CreditTarget.Account(bosa), "1000")

        refused("deposits.withdrawal_not_allowed") {
            at.withdraw("1", bosa, policy = BosaPolicy)
        }
        refused("deposits.withdrawal_not_allowed") {
            at.notice("600", BosaPolicy, bosa)
        }
        assertAmount("1000", balanceOf(bosa))
    }

    @Test
    fun `the product keeps its minimum, its months and its number of withdrawals`() {
        val kept = Setting()
        val minimum = kept.product { it.copy(minimumBalance = BigDecimal("200")) }
        val account = kept.funded(product = minimum)
        refused("deposits.balance_insufficient") { kept.withdraw("800.01", account) }
        assertAmount("800", kept.outlook(account).maximum)
        kept.withdraw("800", account)
        assertAmount("0", kept.outlook(account).maximum)

        val holiday = Setting()
        val december =
            holiday.product(DepositProductType.HOLIDAY) {
                it.copy(withdrawalsFrom = 11, withdrawalsTo = 1)
            }
        // The business date is in June.
        val closed = holiday.funded(product = december)
        refused("deposits.not_withdrawable_now") { holiday.withdraw("1", closed) }
        holiday.outlook(closed).let {
            assertEquals(listOf("deposits.not_withdrawable_now"), it.refusals)
            assertAmount("0", it.maximum)
        }

        val counted = Setting()
        val twice = counted.funded(product = counted.product { it.copy(withdrawalLimitCount = 2) })
        val first = counted.withdraw("1", twice)
        counted.withdraw("1", twice)
        refused("deposits.withdrawal_limit_reached") { counted.withdraw("1", twice) }
        counted.outlook(twice).let {
            assertEquals(2 to 2, it.monthlyLimit to it.madeThisMonth)
            assertEquals(listOf("deposits.withdrawal_limit_reached"), it.refusals)
        }
        giveBack(counted, first)
        counted.withdraw("1", twice)
        fixture.moveTo(counted.society, counted.society.today.plusMonths(1))
        counted.withdraw("1", twice)
    }

    @Test
    fun `a payout that did not arrive puts the money in the account again, once`() {
        val at = Setting()
        val paid = at.withdraw("400")

        giveBack(at, paid)

        assertAmount("1000", balanceOf(at.savings))
        assertEquals("RETURNED", statusOf(paid.id))
        assertFailsWith<IllegalStateException> { giveBack(at, paid) }
        assertAmount("1000", balanceOf(at.savings))
    }

    @Test
    fun `a withdrawal costs its charge, which comes back when the money did not arrive`() {
        val at = Setting()
        val charged =
            at.product { it.copy(charges = DepositCharges(withdrawal = BigDecimal("50"))) }
        val account = at.funded(product = charged)

        assertAmount("50", checkNotNull(at.outlook(account).charge))
        val paid = at.withdraw("400", account)
        assertAmount("550", balanceOf(account))
        val rest = at.withdraw("530", account)
        // What is missing of a charge is not owed.
        assertAmount("0", balanceOf(account))
        val payout =
            dsl.fetchSingle(PAYOUT_INSTRUCTION, PAYOUT_INSTRUCTION.ID.eq(paid.payment?.payoutId))
        assertAmount("400", payout.amount!!)

        giveBack(at, rest)
        assertAmount("550", balanceOf(account))
        giveBack(at, paid)
        assertAmount("1000", balanceOf(account))
    }

    @Test
    fun `a large withdrawal is announced first, and paid once when its day has come`() {
        val at = Setting(NOTICE)

        assertEquals(7, at.outlook().notice?.days)
        at.withdraw("500")
        refused("deposits.withdrawal_notice_required") { at.withdraw("500.01") }
        refused("deposits.withdrawal_notice_not_needed") { at.notice("500") }
        refused("deposits.amount_invalid") { at.notice("600.001") }
        val notice = at.notice("600")
        assertEquals(WithdrawalStatus.NOTICE, notice.status)
        assertEquals(at.society.today.plusDays(7), notice.notice?.availableOn)
        assertNull(notice.payment)
        assertAmount("500", balanceOf(at.savings))
        refused("deposits.withdrawal_notice_running") { at.pay(notice) }

        fixture.moveTo(at.society, at.society.today.plusDays(7))
        refused("deposits.balance_insufficient") { at.pay(notice) }
        fixture.credit(at.society, at.member, CreditTarget.Account(at.savings), "200")
        val paid = at.pay(notice)

        assertEquals(notice.id, paid.id)
        assertEquals(WithdrawalStatus.POSTED, paid.status)
        assertAmount("100", balanceOf(at.savings))
        refused("deposits.withdrawal_not_waiting") { at.pay(notice) }
    }

    @Test
    fun `a notice taken back is not paid any more`() {
        val at = Setting(NOTICE)
        val notice = at.notice("600")

        val cancelled =
            fixture.asOfficer(at.society, at.officer, at.society.branch) {
                withdrawals.cancelNotice(
                    DepositActor(at.officer, at.society.id),
                    SavingsPolicy,
                    notice.id,
                )
            }

        assertEquals(WithdrawalStatus.CANCELLED, cancelled.status)
        fixture.moveTo(at.society, at.society.today.plusDays(7))
        refused("deposits.withdrawal_not_waiting") { at.pay(notice) }
        val audited = audits(at, "savings_withdrawal_notice.")
        assertEquals(2, audited.size)
        audited.forEach { assertFalse("600" in it.replace(IDS, ""), "no amount in the audit") }
    }

    @Test
    fun `enough signatories of a group sign, and a member who may not take part is refused`() {
        val at = Setting()
        val signatories = List(3) { fixture.member(at.society, "M-010$it") }
        val group = fixture.group(at.society, "M-0200", signatories)
        val theirs = at.funded(of = group)
        val (first, second) = signatories

        listOf(emptySet(), setOf(first), setOf(first, second, at.member)).forEach { signed ->
            refused("deposits.signatories_insufficient") {
                at.withdraw("1", theirs, PayWithdrawalCommand(PayoutChannel.CASH, signed))
            }
        }
        at.outlook(theirs).mandate.let {
            assertEquals(signatories.toSet(), it?.signatoryMemberIds)
            assertEquals(2, it?.requiredSignatories)
        }
        val signed = setOf(first, second)
        val paid = at.withdraw("1", theirs, PayWithdrawalCommand(PayoutChannel.CASH, signed))
        assertEquals(signed, paid.payment?.signedBy)
        assertTrue("$first" in audits(at, "deposit_movement.withdraw").single())

        fixture.setMemberStatus(at.member, "SUSPENDED")
        refused("deposits.member_restricted") { at.withdraw("1") }
        assertEquals(listOf("deposits.member_restricted"), at.outlook().refusals)
    }

    @Test
    fun `an officer pays out of their own branch only`() {
        val at = Setting()
        val elsewhere =
            fixture.officer(
                at.society.id,
                DepositPermissions.SAVINGS_WITHDRAW,
                branch = fixture.branch(at.society.id, "TWO"),
            )

        assertFailsWith<ApplicationException> { at.withdraw("1", person = elsewhere) }
        assertFailsWith<ApplicationException> { at.withdraw("1", uuidV7(), person = elsewhere) }
        assertFailsWith<ApplicationException> {
            outlooks.of(DepositActor(elsewhere, at.society.id), SavingsPolicy, at.savings)
        }
        assertAmount("1000", balanceOf(at.savings))
    }

    @Test
    fun `money that payouts would not find does not leave the account`() {
        val at = Setting()
        dsl
            .update(GL_ACCOUNT)
            .setNull(GL_ACCOUNT.DESIGNATION)
            .where(
                GL_ACCOUNT.ID.eq(
                    at.society.tenant.accounts
                        .getValue(AccountRole.PAYOUTS_CLEARING),
                ),
            ).execute()

        refused("deposits.not_cleared_by_payouts") { at.withdraw("1") }
        assertEquals(listOf("deposits.not_cleared_by_payouts"), at.outlook().refusals)
    }

    @Test
    fun `a withdrawal that fails leaves nothing of itself`() {
        val at = Setting()

        fixture.asOfficer(at.society, at.officer, at.society.branch) {
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                withdrawals.withdraw(
                    DepositActor(at.officer, at.society.id),
                    SavingsPolicy,
                    at.savings,
                    BigDecimal.TEN,
                    PayWithdrawalCommand(PayoutChannel.CASH),
                )
                error("injected")
            }
        }
        assertAmount("1000", balanceOf(at.savings))
    }

    @Test
    fun `a repeat of a withdrawal's posting and payout changes nothing`() {
        val at = Setting()
        val movements = context.getBean(DepositMovementService::class.java)
        val dispatcher = context.getBean(PayoutDispatcher::class.java)
        val command =
            WithdrawDepositCommand(
                organisationId = at.society.id,
                actorId = at.officer,
                withdrawalId = uuidV7(),
                accountId = at.savings,
                amount = BigDecimal.TEN,
                today = at.society.today,
                signedBy = emptySet(),
            )

        val effects =
            listOf<Table<*>>(JOURNAL_ENTRY, DEPOSIT_MOVEMENT, PAYOUT_INSTRUCTION, AUDIT_EVENT)
                .associate { it.name to 1L }
        listOf(effects, emptyMap()).forEach { expected ->
            atomicity(at, withdrawal = false).assertLeavesNoTrace(expected) {
                fixture.posting(at.society, person = at.officer) {
                    val movement = movements.withdraw(command)
                    dispatcher.dispatch(
                        PayoutRequest(
                            organisationId = at.society.id,
                            actorId = at.officer,
                            sourceModule = "deposits",
                            sourceReference = movement.sourceReference,
                            memberId = at.member,
                            branchId = at.society.branch,
                            amount = BigDecimal.TEN,
                            currencyCode = "KES",
                            channel = PayoutChannel.CASH,
                            sourceJournalId = movement.journalEntryId,
                            tellerDecides = true,
                        ),
                    )
                }
            }
        }
        assertAmount("990", balanceOf(at.savings))
    }

    /** Takes the money of [paid] back as payments does when a payout failed. */
    private fun giveBack(
        at: Setting,
        paid: SavingsWithdrawal,
    ) {
        val payment = checkNotNull(paid.payment)
        val journal =
            dsl
                .fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.ID.eq(payment.movementId))
                .journalEntryId!!
        val reverser = fixture.officer(at.society.id, "journal.reverse")
        fixture.posting(at.society, person = reverser) {
            payouts.returned(
                ReturnedPayout(
                    at.society.id,
                    reverser,
                    "withdrawal:${paid.id}",
                    at.member,
                    at.society.branch,
                    journal,
                ),
            )
        }
    }

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun audits(
        at: Setting,
        action: String,
    ): List<String> =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.society.id))
            .and(AUDIT_EVENT.ACTION.startsWith(action))
            .fetch { "${it.reason} ${it.metadataJsonb}" }

    private fun atomicity(
        at: Setting,
        withdrawal: Boolean = true,
    ) = FinancialTransactionAtomicityFixture(
        dsl,
        transactionManager,
        (
            listOf<Table<*>>(JOURNAL_ENTRY, DEPOSIT_MOVEMENT, PAYOUT_INSTRUCTION, AUDIT_EVENT) +
                if (withdrawal) listOf(SAVINGS_WITHDRAWAL) else emptyList()
        ).map { table ->
            AtomicityProbe(table.name) {
                val ours =
                    if (table == AUDIT_EVENT) {
                        AUDIT_EVENT.ACTION.eq("deposit_movement.withdraw")
                    } else {
                        DSL.noCondition()
                    }
                val organisation = checkNotNull(table.field("organisation_id", UUID::class.java))
                it.fetchCount(table, organisation.eq(at.society.id).and(ours)).toLong()
            }
        },
        TransactionDefinition.ISOLATION_SERIALIZABLE,
    )

    private fun statusOf(withdrawal: UUID): String =
        dsl.fetchSingle(SAVINGS_WITHDRAWAL, SAVINGS_WITHDRAWAL.ID.eq(withdrawal)).status!!

    private fun balanceOf(account: UUID): BigDecimal =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private companion object {
        val NOTICE =
            mapOf(
                "withdrawal_notice_above" to mapOf("amount" to "500", "currency" to "KES"),
                "withdrawal_notice_days" to 7,
            )
        val IDS = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|\\d{4}-\\d{2}-\\d{2}")
    }
}
