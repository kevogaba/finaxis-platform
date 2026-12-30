package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositRequestKind
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pledges of members' deposits (#590, ADR 0068 D7, N9): money that is held does not leave, no money
 * is held twice, and a pledge covers one obligation only.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DepositHoldServiceIntegrationTests(
    private val dsl: DSLContext,
    private val holds: DepositHolds,
    private val positions: DepositPositions,
    private val transfers: DepositTransferService,
    private val requests: DepositAccountRequestService,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A member with 1,000 in savings and another savings account to move it to. */
    private inner class Setting {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val savings = fixture.openSavings(society, member)
        val other = fixture.openSavings(society, member)
        val lender = fixture.officer(society.id, DepositPermissions.SAVINGS_TRANSFER)
        val journal =
            (
                fixture.credit(
                    society,
                    member,
                    CreditTarget.Account(savings),
                    "1000",
                ) as ObligationOutcome.Applied
            ).journalEntryId

        fun pledge(
            amount: String,
            reference: String = "loan-${uuidV7()}",
            account: UUID = savings,
            kind: PledgeKind = PledgeKind.LOAN_COLLATERAL,
        ) = DepositPledge(account, kind, reference, BigDecimal(amount))

        fun place(vararg pledges: DepositPledge): List<UUID> =
            fixture.posting(society, person = lender) {
                holds.place(society.id, lender, pledges.toList())
            }

        fun lower(
            reference: String,
            remaining: String,
            kind: PledgeKind = PledgeKind.LOAN_COLLATERAL,
        ) = fixture.posting(society, person = lender) {
            holds.lower(society.id, lender, kind, reference, BigDecimal(remaining))
        }

        fun move(amount: String) =
            fixture.posting(society, person = lender) {
                transfers.transfer(
                    DepositActor(lender, society.id),
                    SavingsPolicy,
                    savings,
                    RequestTransferCommand(SavingsPolicy, other, BigDecimal(amount), emptySet()),
                )
            }

        /** Holds [amount] of the savings under a legal order, asked and approved. */
        fun order(amount: String) {
            val codes =
                arrayOf(DepositPermissions.SAVINGS_MAINTAIN, DepositPermissions.SAVINGS_APPROVE)
            val asked =
                requests.request(
                    DepositActor(fixture.officer(society.id, *codes), society.id),
                    SavingsPolicy,
                    savings,
                    DepositAccountAct(
                        DepositRequestKind.PLACE_HOLD,
                        LegalOrder(BigDecimal(amount), "Order 12"),
                    ),
                    "Court order",
                )
            val checker = DepositActor(fixture.officer(society.id, *codes), society.id)
            requests.approve(checker, SavingsPolicy, asked.id)
        }

        fun position() =
            positions.of(society.id, member).savings.single { it.depositAccountId == savings }
    }

    @Test
    fun `what is pledged stays in the account and the rest may leave`() {
        val at = Setting()
        at.place(at.pledge("700"))

        val position = at.position()
        assertAmount("1000", position.balance)
        assertAmount("300", position.available)
        refused("deposits.balance_insufficient") { at.move("300.01") }
        at.move("300")
        assertAmount("0", at.position().available)
    }

    @Test
    fun `a pledge of more than is available is refused, together with the others of its loan`() {
        val at = Setting()
        at.place(at.pledge("600"))

        refused("deposits.balance_insufficient") { at.place(at.pledge("400.01")) }
        refused("deposits.balance_insufficient") { at.place(at.pledge("300"), at.pledge("101")) }
        assertEquals(1, holdsOf(at).size)
        at.place(at.pledge("300"), at.pledge("100"))

        assertAmount("0", at.position().available)
        assertEquals(3, at.position().pledges.size)
    }

    @Test
    fun `one obligation is pledged for once, whichever account it is on`() {
        val at = Setting()
        at.place(at.pledge("10", "loan-1"))
        val second = fixture.member(at.society, "M-0002")
        val theirs = fixture.openSavings(at.society, second)
        fixture.credit(at.society, second, CreditTarget.Account(theirs), "500")

        refused("deposits.hold_reference_in_use") { at.place(at.pledge("10", "loan-1", theirs)) }
        at.place(at.pledge("10", "loan-1", theirs, PledgeKind.GUARANTEE_LIEN))
        at.lower("loan-1", "0")
        at.place(at.pledge("10", "loan-1", theirs))
    }

    @Test
    fun `a pledge goes down with the loan, never up, and ends once`() {
        val at = Setting()
        at.place(at.pledge("700", "loan-1"))

        at.lower("loan-1", "250.50")
        assertAmount("749.50", at.position().available)
        listOf("250.51", "-1", "1.001").forEach {
            refused("deposits.amount_invalid") { at.lower("loan-1", it) }
        }
        refused("deposits.hold_not_active") { at.lower("loan-2", "0") }
        at.lower("loan-1", "0")

        assertAmount("1000", at.position().available)
        assertEquals("RELEASED", holdsOf(at).single().status)
        refused("deposits.hold_not_active") { at.lower("loan-1", "0") }
        val audited = audits(at)
        assertEquals(
            listOf("deposit_hold.place", "deposit_hold.lower", "deposit_hold.release"),
            audited.map { it.action },
        )
        audited.forEach { row ->
            assertEquals(at.lender, row.actorUserId)
            val text = "${row.metadataJsonb}"
            assertTrue(listOf("700", "250.5", "loan-1").none { it in text.replace(UUIDS, "") })
        }
    }

    @Test
    fun `nothing is pledged of an account or by a member that may not`() {
        val at = Setting()

        refused("deposits.hold_account_unknown") {
            at.place(at.pledge("1", account = uuidV7()))
        }
        refused("deposits.hold_account_unknown") {
            at.place(at.pledge("1", account = Setting().savings))
        }
        listOf("0", "-1", "1.001").forEach {
            refused("deposits.amount_invalid") { at.place(at.pledge(it)) }
        }
        setStatus(at.savings, "FROZEN")
        refused("deposits.account_not_open") { at.place(at.pledge("1")) }
        setStatus(at.savings, "OPEN")
        fixture.setMemberStatus(at.member, "EXITING")
        refused("deposits.member_not_eligible") { at.place(at.pledge("1")) }
        assertEquals(0, holdsOf(at).size)
    }

    @Test
    fun `a mistaken receipt is undone unless its money is pledged, whatever an order says`() {
        val at = Setting()
        val reverser = fixture.officer(at.society.id, "journal.reverse")
        at.order("5000")
        assertAmount("0", at.position().available)
        refused("deposits.balance_insufficient") { at.place(at.pledge("1")) }
        refused("deposits.balance_insufficient") { at.move("1") }
        fixture.reverse(at.society, at.journal, reverser)

        val pledged = Setting()
        val other = fixture.officer(pledged.society.id, "journal.reverse")
        pledged.place(pledged.pledge("1", "loan-1"))
        refused("deposits.reversal_exceeds_balance") {
            fixture.reverse(pledged.society, pledged.journal, other)
        }
        pledged.lower("loan-1", "0")
        fixture.reverse(pledged.society, pledged.journal, other)
    }

    @Test
    fun `a pledge and a transfer made at once never both take the same money`() {
        val at = Setting()
        val acts = listOf<() -> Unit>({ at.place(at.pledge("600")) }, { at.move("600") })

        val outcomes =
            acts
                .map { act -> CompletableFuture.supplyAsync { runCatching(act) } }
                .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }

        assertEquals(1, outcomes.count { it.isSuccess }, "$outcomes")
        val lost = outcomes.firstNotNullOf { it.exceptionOrNull() }
        assertEquals("deposits.balance_insufficient", (lost as ApplicationException).code)
        assertAmount("400", at.position().available)
    }

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun holdsOf(at: Setting) =
        dsl
            .selectFrom(DEPOSIT_HOLD)
            .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(at.society.id))
            .fetch()

    private fun audits(at: Setting) =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.society.id))
            .and(AUDIT_EVENT.ACTION.startsWith("deposit_hold."))
            .orderBy(AUDIT_EVENT.ID)
            .fetch()

    private fun setStatus(
        account: UUID,
        status: String,
    ) {
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, status)
            .where(DEPOSIT_ACCOUNT.ID.eq(account))
            .execute()
    }

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private companion object {
        const val TIMEOUT_SECONDS = 60L
        val UUIDS = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|\\d{4}-\\d{2}-\\d{2}")
    }
}
