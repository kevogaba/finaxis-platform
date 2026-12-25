package com.finaxis.platform.shares.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Contributions to share capital (#554, ADR 0064 D4, S2, S12, S17): the journal, the movement, the
 * balance and the tenant's total move together, once, inside the ownership cap.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareMovementServiceIntegrationTests(
    private val dsl: DSLContext,
    private val movements: ShareMovementService,
    private val transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = ShareAccountFixture(context, dsl, database)

    @Test
    fun `the first payment opens the account in the home branch and posts what it holds`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")

        val receipt = fixture.contribute(society, member, "1000", "receipt-1")
        fixture.contribute(society, member, "250.50", "receipt-2")

        val account = dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member))
        assertEquals("M-0001-ORD", account.accountNumber)
        assertEquals(society.branch, account.branchId)
        assertEquals(society.tenant.today, account.openedOn)
        assertAmount("1250.50", balanceOf(member))
        assertAmount("1250.50", totalOf(society))

        val journal =
            dsl.fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(receipt.journalEntryId))
        assertEquals(society.branch, journal.branchId)
        val lines =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch()
        assertEquals(
            listOf(AccountRole.CLEARING, AccountRole.SHARE_CAPITAL).map {
                society.tenant.accounts.getValue(it)
            },
            lines.map { it.glAccountId },
        )
        assertEquals("M-0001-ORD", lines.last().subledgerReference)
    }

    @Test
    fun `an audit row says what moved and never how much`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "777.77", "secret-receipt")

        val row =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.eq("share_movement.contribute"))
                .fetchSingle()
        assertEquals("HIGH", row.severity)
        assertEquals(society.poster, row.actorUserId)
        assertEquals(society.branch, row.branchId)
        val text = row.metadataJsonb.toString()
        assertTrue("CONTRIBUTION" in text)
        listOf("777.77", "secret-receipt", "M-0001").forEach { assertTrue(it !in text, it) }
    }

    @Test
    fun `a repeated payment applies once and a failure leaves nothing`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val effects =
            mapOf(
                "journal_entry" to 1L,
                "share_account" to 1L,
                "share_movement" to 1L,
                "share_balance" to 1L,
                "share_capital_total" to 1L,
                "audit_event" to 1L,
            )

        fixture.asOfficer(society, society.poster, society.branch) {
            atomicity(society).assertRollsBackAtomically(IllegalStateException::class) {
                movements.contribute(command(society, member, "1000"))
                error("injected")
            }
        }
        atomicity(society).assertDuplicateAppliesOnce(effects) {
            fixture.contribute(society, member, "1000", "receipt-1")
        }
        assertAmount("1000", balanceOf(member))

        // The reference names the payment for good: another amount under it is not a repeat.
        val conflict =
            assertFailsWith<ApplicationException> {
                fixture.contribute(society, member, "1001", "receipt-1")
            }
        assertEquals("accounting.posting_request_conflict", conflict.code)
        assertAmount("1000", balanceOf(member))
    }

    @Test
    fun `a payment repeated after the terms changed the same day is still a repeat`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        // The terms the payment is taken under started the day before their successor will.
        database.ownerDsl
            .update(SHARE_PRODUCT_VERSION)
            .set(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM, society.tenant.today.minusDays(1))
            .where(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID.eq(society.product))
            .execute()
        val first = fixture.contribute(society, member, "1000", "receipt-1")
        val others =
            fixture.products.mappingSetWithout(society.tenant, AccountRole.RECOVERY_INCOME)
        fixture.approveTerms(society.tenant, society.product, others)

        val repeat = fixture.contribute(society, member, "1000", "receipt-1")

        assertTrue(repeat.replayed)
        assertEquals(first.journalEntryId, repeat.journalEntryId)
        assertAmount("1000", balanceOf(member))
    }

    @Test
    fun `a payment is refused for who pays, how much and what for`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val applicant = fixture.member(society, null, "DRAFT")
        val exiting = fixture.member(society, "M-0002", "EXITING")

        listOf(applicant, exiting).forEach {
            refused("shares.member_not_eligible") { fixture.contribute(society, it, "1000") }
        }
        listOf("0", "-1", "10.001", "1000000000000000000").forEach {
            refused("shares.amount_invalid") { fixture.contribute(society, member, it) }
        }
        listOf(" ", "x".repeat(151), "reversal:${uuidV7()}").forEach {
            refused("shares.source_reference_invalid") {
                fixture.contribute(society, member, "1000", it)
            }
        }
        assertEquals(0, dsl.fetchCount(SHARE_ACCOUNT, SHARE_ACCOUNT.ORGANISATION_ID.eq(society.id)))
    }

    @Test
    fun `a closed account takes no payment and pays none back`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1000")
        dsl
            .update(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.STATUS, "CLOSED")
            .set(SHARE_ACCOUNT.CLOSED_ON, society.tenant.today)
            .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
            .execute()

        refused("shares.account_closed") { fixture.contribute(society, member, "20") }
        assertAmount("1000", balanceOf(member))
    }

    @Test
    fun `a branch officer posts in their own branch only`() {
        val society = fixture.society()
        val other = fixture.branch(society.id, "TWO")
        val officer = fixture.officer(society.id, SharePermissions.MOVEMENT_POST, branch = other)
        val here = fixture.member(society, "M-0001", branch = other)
        val elsewhere = fixture.member(society, "M-0002")

        fixture.contribute(society, here, "1000", by = officer)
        // Unnamed, as a read's refusal is: the branch hides whether the member exists.
        assertFailsWith<ForbiddenOperationException> {
            fixture.contribute(society, elsewhere, "1000", by = officer)
        }
        assertFailsWith<MissingPermissionException> {
            fixture.contribute(society, here, "1000", by = fixture.products.outsider())
        }
        // The account stays where it opened, whatever the member's branch is later (S17).
        assertEquals(
            other,
            dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(here)).branchId,
        )
    }

    @Test
    fun `no member holds more of the capital than the cap, above the by-law minimum`() {
        val society = fixture.society(cap = "20")
        val members = (1..5).map { fixture.member(society, "M-000$it") }
        // Each may pay the minimum, though the first of them then holds the whole capital.
        members.forEach { fixture.contribute(society, it, "1000") }

        refused("shares.ownership_cap_exceeded") {
            fixture.contribute(society, members.first(), "0.01")
        }
        // 1250 of 6250 is exactly 20 percent, and one cent more is not.
        val sixth = fixture.member(society, "M-0006")
        fixture.contribute(society, sixth, "1000")
        fixture.contribute(society, members.first(), "250")
        refused("shares.ownership_cap_exceeded") {
            fixture.contribute(society, members.first(), "0.01")
        }
        assertAmount("6250", totalOf(society))
    }

    @Test
    fun `the cap counts every product a member holds`() {
        val society = fixture.society(cap = "60")
        val voluntary = fixture.product(society.tenant, "VOL", ShareClass.VOLUNTARY)
        val (first, second) = listOf("M-0001", "M-0002").map { fixture.member(society, it) }
        listOf(first, second).forEach { fixture.contribute(society, it, "1000") }

        refused("shares.ownership_cap_exceeded") {
            fixture.contribute(society, first, "501", product = voluntary)
        }
        fixture.contribute(society, first, "500", product = voluntary)
        assertAmount("2500", totalOf(society))
    }

    @Test
    fun `a tenant whose pack states no cap takes the minimum and nothing above it`() {
        val society = fixture.society(cap = null)
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1000")

        refused("regulatory.parameter_missing") { fixture.contribute(society, member, "1") }
    }

    @Test
    fun `payments made at once are all counted`() {
        val society = fixture.society()
        val members = listOf("M-0001", "M-0002").map { fixture.member(society, it) }

        (1..6)
            .map { attempt ->
                CompletableFuture.runAsync { submit(society, members[attempt % 2]) }
            }.forEach { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }

        members.forEach { assertAmount("300", balanceOf(it)) }
        assertAmount("600", totalOf(society))
        assertAmount("600", summed(society))
    }

    /**
     * Pays as a client does: a payment that lost every serialization race was rolled back whole, so
     * the same one is sent again.
     */
    private fun submit(
        society: Society,
        member: UUID,
    ) {
        val reference = "receipt-${uuidV7()}"
        repeat(CLIENT_SUBMISSIONS) {
            try {
                fixture.contribute(society, member, "100", reference)
                return
            } catch (exhausted: ConflictException) {
                if (exhausted.code != PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) throw exhausted
            }
        }
        throw AssertionError("$reference was not paid in $CLIENT_SUBMISSIONS submissions")
    }

    private fun command(
        society: Society,
        member: UUID,
        amount: String,
    ) = ContributeSharesCommand(
        ShareActor(society.poster, society.id),
        member,
        society.product,
        BigDecimal(amount),
        "rolled-back",
    )

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    it
                        .fetchCount(
                            JOURNAL_ENTRY,
                            JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id),
                        ).toLong()
                },
                AtomicityProbe("share_account") {
                    it
                        .fetchCount(
                            SHARE_ACCOUNT,
                            SHARE_ACCOUNT.ORGANISATION_ID.eq(society.id),
                        ).toLong()
                },
                AtomicityProbe("share_movement") {
                    it
                        .fetchCount(SHARE_MOVEMENT, SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id))
                        .toLong()
                },
                AtomicityProbe("share_balance") {
                    it
                        .fetchCount(
                            SHARE_BALANCE,
                            SHARE_BALANCE.ORGANISATION_ID.eq(society.id),
                        ).toLong()
                },
                AtomicityProbe("share_capital_total") {
                    it
                        .fetchCount(
                            SHARE_CAPITAL_TOTAL,
                            SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id),
                        ).toLong()
                },
                AtomicityProbe("audit_event") {
                    it
                        .fetchCount(
                            AUDIT_EVENT,
                            AUDIT_EVENT.ORGANISATION_ID.eq(society.id),
                            AUDIT_EVENT.ACTION.eq("share_movement.contribute"),
                        ).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun balanceOf(member: UUID): BigDecimal =
        dsl
            .select(SHARE_BALANCE.PAID_AMOUNT)
            .from(SHARE_BALANCE)
            .join(SHARE_ACCOUNT)
            .on(SHARE_ACCOUNT.ID.eq(SHARE_BALANCE.SHARE_ACCOUNT_ID))
            .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
            .fetchSingle()
            .value1()!!

    private fun totalOf(society: Society): BigDecimal =
        dsl
            .fetchSingle(
                SHARE_CAPITAL_TOTAL,
                SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id),
            ).paidAmount!!

    private fun summed(society: Society): BigDecimal =
        dsl
            .select(DSL.sum(SHARE_MOVEMENT.AMOUNT))
            .from(SHARE_MOVEMENT)
            .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id))
            .fetchSingle()
            .value1()

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private companion object {
        const val TIMEOUT_SECONDS = 60L
        const val CLIENT_SUBMISSIONS = 10
    }
}
