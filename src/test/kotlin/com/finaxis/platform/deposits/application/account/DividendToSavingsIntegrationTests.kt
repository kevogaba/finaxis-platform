package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.DividendPayoutRoute
import org.jooq.DSLContext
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A dividend on shares paid into savings (#594, ADR 0068 N3): once, out of the account it was
 * credited to, or left payable with nothing written.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DividendToSavingsIntegrationTests(
    private val dsl: DSLContext,
    private val payout: DividendToSavings,
    private val ledger: DepositLedgerPosting,
    private val positions: DepositPositionStore,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `a dividend goes into the member's oldest savings account`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val savings = fixture.openSavings(society, member)
        val later = fixture.openSavings(society, member)
        val payment = payment(society, member)

        val receipt = assertNotNull(pay(society, payment))

        assertEquals(DividendPayoutRoute.SAVINGS, payout.route)
        assertAmount("80", balanceOf(savings))
        assertAmount("0", balanceOf(later))
        val movement =
            dsl.fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(savings))
        assertEquals("TRANSFER_IN", movement.movementType)
        assertEquals(receipt.journalEntryId, movement.journalEntryId)
        assertEquals("dividend:${payment.allocationId}:1", movement.sourceReference)
        assertEquals(
            listOf(AccountRole.MEMBER_PAYABLE to null, AccountRole.SAVINGS_DEPOSITS to NUMBER),
            linesOf(society, receipt.journalEntryId),
        )
    }

    @Test
    fun `savings in another branch are credited there`() {
        val society = fixture.society()
        fixture.linkBranches(society)
        fixture.grant(society.id, society.cashier, "journal.post_inter_branch")
        val branch = fixture.branch(society.id, "TWO")
        val member = fixture.member(society, "M-0001", branch = branch)
        val savings = fixture.openSavings(society, member)

        val receipt = assertNotNull(pay(society, payment(society, member)))

        val journals = receipt.journals.associate { it.branchId to it.journalEntryId }
        assertEquals(setOf<UUID?>(society.branch, branch), journals.keys)
        val movement =
            dsl.fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(savings))
        assertEquals(journals[branch], movement.journalEntryId)
        assertAmount("80", balanceOf(savings))
    }

    @Test
    fun `it stays payable when the member has no savings account or is leaving`() {
        val society = fixture.society()
        val none = fixture.member(society, "M-0001")
        fixture.contribute(society, none, "500")
        val leaving = fixture.member(society, "M-0002")
        fixture.openSavings(society, leaving)
        val foreign = fixture.member(society, "M-0003")
        fixture.openSavings(society, foreign)
        val payments =
            listOf(
                payment(society, none),
                payment(society, leaving),
                payment(society, foreign).copy(currencyCode = "USD"),
                payment(society, uuidV7()),
            )
        fixture.setMemberStatus(leaving, "EXITING")
        val before = journalsOf(society)

        payments.forEach { assertNull(pay(society, it)) }

        assertEquals(before, journalsOf(society))
    }

    @Test
    fun `it stays payable when savings would take it from another account of the ledger`() {
        val society = fixture.society()
        val elsewhere = fixture.products.plainLiability(society.tenant)
        val set =
            fixture.products.mappingSetWith(
                society.tenant,
                mapOf(AccountRole.MEMBER_PAYABLE to elsewhere),
            )
        val product =
            fixture.product(society.tenant, SavingsPolicy, DepositProductType.ORDINARY, "ALT") {
                it.copy(mappingSetId = set)
            }
        val member = fixture.member(society, "M-0001")
        val savings = fixture.openSavings(society, member, product)
        val payment = payment(society, member)
        val before = journalsOf(society)

        assertNull(pay(society, payment))
        // The transaction it was asked in goes on, as the payout of the others needs.
        assertNotNull(
            fixture.posting(society) {
                assertNull(payout.pay(payment))
                checkNotNull(positions.lockAccount(society.id, savings))
            },
        )
        assertEquals(before, journalsOf(society))
        assertAmount("0", balanceOf(savings))
    }

    @Test
    fun `a payment that fails leaves nothing of itself, and names nobody`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.openSavings(society, member)
        val payment = payment(society, member)
        val atomicity =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.auditEventRows(
                        society.id,
                        "deposit_movement.transfer",
                        "SUCCESS",
                    ),
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        val before = journalsOf(society)

        fixture.asOfficer(society, society.cashier, society.branch) {
            atomicity.assertRollsBackAtomically(IllegalStateException::class) {
                assertNotNull(payout.pay(payment))
                error("injected")
            }
        }

        assertEquals(before, journalsOf(society))
        assertFalse("$member" in "$payment")
        assertNotNull(pay(society, payment), "it can be tried again")
    }

    private fun pay(
        society: Society,
        payment: DividendPayment,
    ): PostingReceipt? = fixture.posting(society) { Paid(payout.pay(payment)) }.receipt

    /** A posting transaction answers something, also when nothing was paid. */
    private class Paid(
        val receipt: PostingReceipt?,
    )

    /** A dividend of 80 in the head office, payable by a journal of the society's own set. */
    private fun payment(
        society: Society,
        member: UUID,
    ): DividendPayment {
        val payer = fixture.member(society, "P-${uuidV7()}")
        val account = fixture.openSavings(society, payer)
        val journal =
            fixture.posting(society) {
                ledger
                    .post(
                        DepositPosting(
                            checkNotNull(positions.lockAccount(society.id, account)),
                            DepositPostingEvent.REFUND_RETURNED,
                            BigDecimal("80"),
                            "declared-${uuidV7()}",
                            society.tenant.mappingSetId,
                            society.cashier,
                        ),
                    ).journalEntryId
            }
        return DividendPayment(
            organisationId = society.id,
            actorId = society.cashier,
            memberId = member,
            shareAccountId = uuidV7(),
            branchId = society.branch,
            allocationId = uuidV7(),
            attempt = 1,
            shareProductId = uuidV7(),
            dividendJournalId = journal,
            amount = BigDecimal("80"),
            currencyCode = "KES",
        )
    }

    /** The role each line posted to and the account number it carries, in the journal's order. */
    private fun linesOf(
        society: Society,
        journal: UUID,
    ): List<Pair<AccountRole, String?>> {
        val roles =
            society.tenant.accounts.entries
                .associate { it.value to it.key }
        return dsl
            .selectFrom(JOURNAL_LINE)
            .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
            .orderBy(JOURNAL_LINE.LINE_NUMBER)
            .fetch { roles.getValue(it.glAccountId!!) to it.subledgerReference }
    }

    private fun journalsOf(society: Society): Int =
        dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))

    private fun balanceOf(account: UUID): BigDecimal =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private companion object {
        const val NUMBER = "S-M-0001-SAV"
    }
}
