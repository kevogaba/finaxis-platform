package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.JournalReversalFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.DailyBalanceStore
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A revaluation journal against PostgreSQL through the production engine and reversal (`V54`, ADR
 * 0055 decisions 3 and 4): a line with no amount in its own currency moves the functional figure
 * of a foreign account and leaves its own-currency figure alone, in the journal and in the
 * daily-balance projection, and its reversal mirrors it. Only a `REVALUATION` journal, and the
 * reversal of one, may hold such a line, and only they may post to the `FX_REVALUATION` account.
 *
 * The run that books a real revaluation is a later change, so the journal is posted here through
 * the engine's own request, as the run will.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class FxRevaluationLedgerIntegrationTests(
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val postingService: PostingService,
    private val projection: DailyBalanceProjectionService,
    private val store: DailyBalanceStore,
    private val dsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val schema = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            schema,
            postings,
        )

    @Test
    fun `a revaluation moves the functional figure only, and its reversal moves it back`() {
        val tenant = fx.provisionTenant("fx-revaluation-ledger")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val revaluation = revaluationAccount(tenant)
        post(tenant, JournalEntryType.STANDARD, "opening") {
            listOf(
                foreign(usd, PostingSide.DEBIT, "100.00", "130", "13000.00"),
                kes(tenant.creditAccountId, PostingSide.CREDIT, "13000.00"),
            )
        }
        val key = BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES")

        val revaluationJournal =
            post(tenant, JournalEntryType.REVALUATION, "close-2026-08") {
                listOf(
                    foreign(usd, PostingSide.DEBIT, "0.00", "132", "200.00"),
                    kes(revaluation, PostingSide.CREDIT, "200.00"),
                )
            }

        assertZeroLine(revaluationJournal.journalEntryId, usd, "DEBIT")
        assertEquals(
            JournalEntryType.REVALUATION.name,
            entryTypeOf(revaluationJournal.journalEntryId),
        )
        projection.settleDay(tenant.organisationId, tenant.businessDate)
        val revalued = assertNotNull(store.latestRowAsOf(key, tenant.businessDate))
        assertEquals(0, BigDecimal("13200").compareTo(revalued.closingSignedFunctional))
        assertEquals(0, BigDecimal("100").compareTo(revalued.closingSignedAccountCurrency))
        assertEquals(2, revalued.lineCount, "the zero line is counted like any other")
        assertProved(tenant, usd)

        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, revaluationJournal.journalEntryId, "Rate corrected"),
                )
            }

        assertZeroLine(reversal.journalEntryId, usd, "CREDIT")
        projection.settleDay(tenant.organisationId, tenant.businessDate)
        val restored = assertNotNull(store.latestRowAsOf(key, tenant.businessDate))
        assertEquals(0, BigDecimal("13000").compareTo(restored.closingSignedFunctional))
        assertEquals(0, BigDecimal("100").compareTo(restored.closingSignedAccountCurrency))
        assertProved(tenant, usd)
    }

    @Test
    fun `a day holding only a zero-amount line projects and proves`() {
        val tenant = schema.createTenant("fx-revaluation-zero-day")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val first = LocalDate.of(2026, 8, 10)
        val second = LocalDate.of(2026, 8, 11)
        insertJournal(tenant, usd, "STANDARD", first, "100.000000", "130", "13000.000000")
        insertJournal(tenant, usd, "REVALUATION", second, "0.000000", "132", "200.000000")

        projection.settleDay(tenant.organisationId, first)
        projection.settleDay(tenant.organisationId, second)

        val key = BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES")
        val latest = assertNotNull(store.latestRowAsOf(key, second))
        assertEquals(second, latest.postingDate)
        assertEquals(0, BigDecimal("200").compareTo(latest.debitFunctional))
        assertEquals(0, BigDecimal.ZERO.compareTo(latest.debitAccountCurrency))
        assertEquals(0, BigDecimal.ZERO.compareTo(latest.creditAccountCurrency))
        assertEquals(0, BigDecimal("13200").compareTo(latest.closingSignedFunctional))
        assertEquals(0, BigDecimal("100").compareTo(latest.closingSignedAccountCurrency))
        assertTrue(store.drift(tenant.organisationId, usd, first, second).isEmpty())
        assertTrue(store.openingChainBreaks(tenant.organisationId, usd, first, second).isEmpty())
    }

    @Test
    fun `an ordinary journal holds neither a zero foreign line nor the revaluation account`() {
        val tenant = fx.provisionTenant("fx-revaluation-refusals")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val revaluation = revaluationAccount(tenant)

        val zeroForeign =
            assertFailsWith<InvalidOperationException> {
                post(tenant, JournalEntryType.STANDARD, "zero-standard") {
                    listOf(
                        foreign(usd, PostingSide.DEBIT, "0.00", "132", "200.00"),
                        kes(tenant.creditAccountId, PostingSide.CREDIT, "200.00"),
                    )
                }
            }
        assertEquals(MoneyPolicy.AMOUNT_NOT_POSITIVE, zeroForeign.code)

        listOf(JournalEntryType.STANDARD, JournalEntryType.MANUAL).forEach { type ->
            val restricted =
                assertFailsWith<InvalidOperationException> {
                    post(tenant, type, "ordinary-${type.name}") {
                        listOf(
                            kes(tenant.debitAccountId, PostingSide.DEBIT, "10.00"),
                            kes(revaluation, PostingSide.CREDIT, "10.00"),
                        )
                    }
                }
            assertEquals(PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED, restricted.code)
        }
        assertEquals(0, journalCount(tenant.organisationId), "nothing was written")
    }

    /** The revaluation's line on [account]: no own-currency amount, 200 functional at 132. */
    private fun assertZeroLine(
        journalEntryId: UUID,
        account: UUID,
        direction: String,
    ) {
        val line = lineOf(journalEntryId, account)
        assertEquals(direction, line.direction)
        assertEquals(0, BigDecimal.ZERO.compareTo(line.amount), "no own-currency amount")
        assertEquals(0, BigDecimal("200").compareTo(line.functionalAmount))
        assertEquals(0, BigDecimal("132").compareTo(line.exchangeRate))
    }

    private fun assertProved(
        tenant: JournalReversalFixture.Tenant,
        account: UUID,
    ) {
        val date = tenant.businessDate
        assertTrue(store.drift(tenant.organisationId, account, date, date).isEmpty())
    }

    private fun post(
        tenant: JournalReversalFixture.Tenant,
        type: JournalEntryType,
        reference: String,
        legs: () -> List<PostingLeg>,
    ): PostingReceipt =
        fx.inContext(tenant, MAKER) {
            postings.execute("Posting a revaluation scenario's journal") {
                engine.post(
                    LedgerPostingRequest(
                        context = AccountingContext(tenant.organisationId, tenant.branchId, MAKER),
                        source =
                            AccountingSourceReference(
                                AccountingSourceReference.ACCOUNTING_MODULE,
                                "FX_REVALUATION",
                                uuidV7(),
                                reference,
                            ),
                        eventCode = "FX_REVALUATION",
                        entryType = type,
                    ),
                ) { ResolvedLegs(legs(), null) }
            }
        }

    private fun foreign(
        account: UUID,
        side: PostingSide,
        amount: String,
        rate: String,
        functional: String,
    ) = PostingLeg(
        account,
        side,
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
        functionalAmount = BigDecimal(functional),
    )

    private fun kes(
        account: UUID,
        side: PostingSide,
        amount: String,
    ) = PostingLeg(account, side, MonetaryAmount(BigDecimal(amount), "KES"))

    /** The tenant's `FX_REVALUATION` account: an expense, postable, never manual. */
    private fun revaluationAccount(tenant: JournalReversalFixture.Tenant): UUID =
        chart.insertAccount(
            tenant.organisationId,
            "5990",
            accountClass = "EXPENSE",
            designation = "FX_REVALUATION",
        )

    private fun insertJournal(
        tenant: JournalSchemaFixture.Tenant,
        account: UUID,
        type: String,
        day: LocalDate,
        amount: String,
        rate: String,
        functional: String,
    ) {
        val functionalAmount = BigDecimal(functional)
        schema.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    tenant,
                    entryType = type,
                    totalDebit = functionalAmount,
                    totalCredit = functionalAmount,
                    businessDate = day,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = account,
                amount = BigDecimal(amount),
                functionalAmount = functionalAmount,
                exchangeRate = BigDecimal(rate),
                postingDate = day,
                currencyCode = "USD",
            )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = functionalAmount,
                postingDate = day,
            )
        }
    }

    private fun lineOf(
        journalEntryId: UUID,
        account: UUID,
    ) = dsl
        .selectFrom(JOURNAL_LINE)
        .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
        .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
        .fetchSingle()

    private fun entryTypeOf(journalEntryId: UUID): String? =
        dsl
            .select(JOURNAL_ENTRY.ENTRY_TYPE)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .fetchSingle()
            .value1()

    private fun journalCount(organisationId: UUID): Int =
        dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
}
