package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.JournalReversalFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.DailyBalanceStore
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.reconciliation.JournalProofOutcome
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The realised gain or loss of a settlement against PostgreSQL through the production engine and
 * reversal (`V57`, ADR 0058): a flagged line is restated at the carrying value of its own account
 * and branch scope, the engine derives the realised line on the `FX_REALISED` account, the market
 * value is kept beside the carried one, the journal balances and its header agrees with its lines,
 * the posting is atomic and replays once, and its reversal returns the account and the realised
 * account exactly.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class RealisedFxSettlementIntegrationTests(
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val postingService: PostingService,
    private val projection: DailyBalanceProjectionService,
    private val store: DailyBalanceStore,
    private val integrity: JournalIntegrityStore,
    private val scheduledProof: JournalIntegrityScheduledProof,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    private val database: SharedTestContainers.IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val schema = JournalSchemaFixture(dsl)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))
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
    fun `a partial collection is carried at the booking rate and realises the difference`() {
        val tenant = fx.provisionTenant("realised-fx-partial")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val realised = realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")

        val settlement = collect(tenant, usd, "400.00", "132", "52800.00", "collect-1")

        assertEquals(3, settlement.lineCount, "the caller wrote two lines, the engine added one")
        val receivable = lineOf(settlement.journalEntryId, usd)
        assertEquals(0, BigDecimal("51800").compareTo(receivable.functionalAmount), "carried")
        assertEquals(0, BigDecimal("52800").compareTo(receivable.marketFunctionalAmount), "market")
        assertEquals(0, BigDecimal("132").compareTo(receivable.exchangeRate), "the declared rate")
        val gain = lineOf(settlement.journalEntryId, realised)
        assertEquals("CREDIT", gain.direction)
        assertEquals(0, BigDecimal("1000").compareTo(gain.functionalAmount))
        assertNull(gain.marketFunctionalAmount)
        val header =
            dsl
                .selectFrom(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ID.eq(settlement.journalEntryId))
                .fetchSingle()
        assertEquals(3, header.lineCount)
        assertEquals(0, BigDecimal("52800").compareTo(header.totalDebitFunctional))
        assertEquals(0, BigDecimal("52800").compareTo(header.totalCreditFunctional))
        assertEquals("KES", header.currencyCode, "a USD receivable and a KES line are mixed")
        assertEquals(0, BigDecimal("600").compareTo(ownBalance(usd)))
        assertEquals(0, BigDecimal("77700").compareTo(functionalBalance(usd)))
        projection.settleDay(tenant.organisationId, tenant.businessDate)
        assertTrue(
            store
                .drift(tenant.organisationId, usd, tenant.businessDate, tenant.businessDate)
                .isEmpty(),
        )
    }

    @Test
    fun `the operator proof passes a sound ledger and lists a rewritten realised line`() {
        val tenant = fx.provisionTenant("realised-fx-proof")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val realised = realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        val settlement = collect(tenant, usd, "400.00", "132", "52800.00", "collect-proof")
        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(
                fx.command(tenant, settlement.journalEntryId, "Collected in error"),
            )
        }
        val day = tenant.businessDate

        assertTrue(proofs.realisedFx(tenant.organisationId, day, day).isEmpty(), "a sound ledger")

        database.ownerDsl.execute(
            "UPDATE journal_line SET amount = amount + 1, " +
                "functional_amount = functional_amount + 1 " +
                "WHERE journal_entry_id = '${settlement.journalEntryId}' " +
                "AND gl_account_id = '$realised'",
        )

        val listed = proofs.realisedFx(tenant.organisationId, day, day)
        assertTrue(listed.any { it["journal_entry_id"] == settlement.journalEntryId }, "$listed")
    }

    @Test
    fun `the scheduled proof lists what the operator proof lists and counts it per tenant`() {
        val tenant = fx.provisionTenant("realised-fx-scheduled")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val realised = realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        val settlement = collect(tenant, usd, "400.00", "132", "52800.00", "collect-scheduled")
        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(
                fx.command(tenant, settlement.journalEntryId, "Collected in error"),
            )
        }
        val day = tenant.businessDate
        assertEquals(
            emptyList(),
            integrity.realisedFxViolations(tenant.organisationId, day, day, 100),
            "a sound ledger, its reversal included",
        )
        assertEquals(
            JournalProofOutcome.SOUND,
            scheduledProof.prove(tenant.organisationId).outcome,
        )

        database.ownerDsl.execute(
            "UPDATE journal_line SET amount = amount + 1, " +
                "functional_amount = functional_amount + 1 " +
                "WHERE journal_entry_id = '${settlement.journalEntryId}' " +
                "AND gl_account_id = '$realised'",
        )

        val operator = proofs.realisedFx(tenant.organisationId, day, day)
        val scheduled = integrity.realisedFxViolations(tenant.organisationId, day, day, 100)
        assertTrue(scheduled.isNotEmpty())
        assertEquals(
            operator.map { it["journal_entry_id"] }.toSet(),
            scheduled.map { it.journalEntryId }.toSet(),
            "the same journals as the operator file",
        )
        assertEquals(
            operator.map { it["entry_number"] as Long }.sorted(),
            scheduled.map { it.entryNumber }.sorted(),
        )
        assertEquals(
            emptyList(),
            integrity.realisedFxViolations(
                tenant.organisationId,
                day.plusDays(1),
                day.plusDays(2),
                100,
            ),
            "bounded by its window",
        )
        assertEquals(
            1,
            integrity.realisedFxViolations(tenant.organisationId, day, day, 1).size,
            "bounded by its limit",
        )
        assertEquals(
            scheduled.size,
            scheduledProof.prove(tenant.organisationId).realisedFxViolations,
        )
    }

    @Test
    fun `a year-end closing journal that clears the realised account is not a finding`() {
        val tenant = fx.provisionTenant("realised-fx-year-close")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val realised = realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        collect(tenant, usd, "400.00", "132", "52800.00", "collect-before-close")
        val day = tenant.businessDate
        val ledger =
            JournalSchemaFixture.Tenant(
                tenant.organisationId,
                tenant.branchId,
                tenant.periodId,
                tenant.debitAccountId,
                tenant.creditAccountId,
            )
        // The close clears the realised gain (credit 1000) with a CLOSING journal, which carries
        // no market amount: ADR 0059 admits CLOSING on the realised account.
        schema.inTransaction { journal ->
            val closing =
                journal.insertJournalEntry(
                    ledger,
                    entryType = "CLOSING",
                    totalDebit = BigDecimal("1000"),
                    totalCredit = BigDecimal("1000"),
                    businessDate = day,
                )
            journal.insertJournalLine(
                ledger,
                closing,
                lineNumber = 1,
                glAccountId = realised,
                amount = BigDecimal("1000"),
                postingDate = day,
            )
            journal.insertJournalLine(
                ledger,
                closing,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = BigDecimal("1000"),
                postingDate = day,
            )
        }

        assertEquals(emptyList(), proofs.realisedFx(tenant.organisationId, day, day))
        assertEquals(
            emptyList(),
            integrity.realisedFxViolations(tenant.organisationId, day, day, 100),
            "a sound ledger after a year close",
        )
    }

    @Test
    fun `an opening journal that opens the realised account is not a finding`() {
        val tenant = fx.provisionTenant("realised-fx-opening")
        val realised = realisedAccount(tenant)
        val day = tenant.businessDate
        val ledger =
            JournalSchemaFixture.Tenant(
                tenant.organisationId,
                tenant.branchId,
                tenant.periodId,
                tenant.debitAccountId,
                tenant.creditAccountId,
            )
        // R5 (#520, ADR 0061 B6): an approved opening may open the realised account with a balance
        // no settlement produced. It is an opening, not a realised line: the proof stays silent.
        schema.inTransaction { journal ->
            val opening =
                journal.insertJournalEntry(
                    ledger,
                    entryType = "OPENING",
                    totalDebit = BigDecimal("1000"),
                    totalCredit = BigDecimal("1000"),
                    businessDate = day,
                )
            journal.insertJournalLine(
                ledger,
                opening,
                lineNumber = 1,
                glAccountId = realised,
                amount = BigDecimal("1000"),
                postingDate = day,
            )
            journal.insertJournalLine(
                ledger,
                opening,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = BigDecimal("1000"),
                postingDate = day,
            )
        }

        assertEquals(emptyList(), proofs.realisedFx(tenant.organisationId, day, day))
        assertEquals(
            emptyList(),
            integrity.realisedFxViolations(tenant.organisationId, day, day, 100),
            "an opening is never a realised line",
        )
    }

    @Test
    fun `closing the position clears it exactly and a loss debits the realised account`() {
        val tenant = fx.provisionTenant("realised-fx-close")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val realised = realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        collect(tenant, usd, "400.00", "132", "52800.00", "collect-1")

        val closing = collect(tenant, usd, "600.00", "128", "76800.00", "collect-2")

        val receivable = lineOf(closing.journalEntryId, usd)
        assertEquals(0, BigDecimal("77700").compareTo(receivable.functionalAmount), "the whole Φ")
        val loss = lineOf(closing.journalEntryId, realised)
        assertEquals("DEBIT", loss.direction)
        assertEquals(0, BigDecimal("900").compareTo(loss.functionalAmount))
        assertEquals(0, BigDecimal.ZERO.compareTo(ownBalance(usd)))
        assertEquals(0, BigDecimal.ZERO.compareTo(functionalBalance(usd)), "no residue stranded")
        assertEquals(0, BigDecimal("100").compareTo(functionalBalance(realised).negate()))
    }

    @Test
    fun `a settlement is refused with no realised account, past the balance or away from it`() {
        val tenant = fx.provisionTenant("realised-fx-refusals")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        val before = journalCount(tenant.organisationId)

        val missing =
            assertFailsWith<InvalidOperationException> {
                collect(tenant, usd, "400.00", "132", "52800.00", "no-account")
            }
        assertEquals(PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING, missing.code)
        realisedAccount(tenant)
        val tooMuch =
            assertFailsWith<InvalidOperationException> {
                collect(tenant, usd, "1000.01", "132", "132001.32", "too-much")
            }
        assertEquals(PostingErrorCodes.SETTLEMENT_NOT_REDUCING, tooMuch.code)
        val wrongWay =
            assertFailsWith<InvalidOperationException> {
                post(tenant, "wrong-way") {
                    listOf(
                        kes(tenant.debitAccountId, PostingSide.CREDIT, "52800.00"),
                        foreign(usd, PostingSide.DEBIT, "400.00", "132", "52800.00", true),
                    )
                }
            }
        assertEquals(PostingErrorCodes.SETTLEMENT_NOT_REDUCING, wrongWay.code)

        assertEquals(before, journalCount(tenant.organisationId), "nothing was written")
    }

    @Test
    fun `a head office settlement reads head office alone, not a branch's position`() {
        val tenant = fx.provisionTenant("realised-fx-scope")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        // A second position of the same account in another branch scope: a branchless journal.
        val branchless =
            fx.inContext(tenant, MAKER) {
                postings.execute("Booking a head-office position") {
                    engine.post(request(tenant, "book-ho", tenant.organisationId, null)) {
                        ResolvedLegs(
                            listOf(
                                foreign(usd, PostingSide.DEBIT, "10.00", "100", "1000.00"),
                                kes(tenant.creditAccountId, PostingSide.CREDIT, "1000.00"),
                            ),
                            null,
                        )
                    }
                }
            }
        assertEquals(2, branchless.lineCount)

        // The branch's 1000 USD would cover 400, but head office holds 10: refused.
        val refused =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, MAKER) {
                    postings.execute("Settling more than head office holds") {
                        engine.post(request(tenant, "collect-ho", tenant.organisationId, null)) {
                            ResolvedLegs(
                                collectionLegs(tenant, usd, "400.00", "132", "52800.00"),
                                null,
                            )
                        }
                    }
                }
            }
        assertEquals(PostingErrorCodes.SETTLEMENT_NOT_REDUCING, refused.code)
    }

    @Test
    fun `the posting commits atomically, replays once and its reversal returns every balance`() {
        val tenant = fx.provisionTenant("realised-fx-atomic")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val realised = realisedAccount(tenant)
        book(tenant, usd, "1000.00", "129.5", "129500.00")
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                ),
            )
        val source = uuidV7()

        val (first, second) =
            harness.assertDuplicateAppliesOnce(
                mapOf(
                    "posting_request" to 1L,
                    "journal_entry" to 1L,
                    "journal_line" to 3L,
                    "reference_sequence[JOURNAL]" to 1L,
                ),
            ) {
                post(tenant, "collect-atomic", source) {
                    collectionLegs(tenant, usd, "400.00", "132", "52800.00")
                }
            }

        assertEquals(first.journalEntryId, second.journalEntryId)
        assertEquals(0, BigDecimal("600").compareTo(ownBalance(usd)), "the retry settled once")
        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, first.journalEntryId, "Collected in error"),
                )
            }

        val mirrored = lineOf(reversal.journalEntryId, usd)
        assertEquals("DEBIT", mirrored.direction)
        assertEquals(0, BigDecimal("51800").compareTo(mirrored.functionalAmount), "carries C")
        assertNull(mirrored.marketFunctionalAmount, "a reversal is not a new settlement")
        assertEquals("DEBIT", lineOf(reversal.journalEntryId, realised).direction)
        assertEquals(0, BigDecimal("1000").compareTo(ownBalance(usd)))
        assertEquals(0, BigDecimal("129500").compareTo(functionalBalance(usd)))
        assertEquals(0, BigDecimal.ZERO.compareTo(functionalBalance(realised)))
    }

    /** The opening position: [amount] USD at [rate] against a KES credit account. */
    private fun book(
        tenant: JournalReversalFixture.Tenant,
        usd: UUID,
        amount: String,
        rate: String,
        functional: String,
    ) = post(tenant, "book-$amount") {
        listOf(
            foreign(usd, PostingSide.DEBIT, amount, rate, functional),
            kes(tenant.creditAccountId, PostingSide.CREDIT, functional),
        )
    }

    private fun collect(
        tenant: JournalReversalFixture.Tenant,
        usd: UUID,
        amount: String,
        rate: String,
        functional: String,
        reference: String,
    ) = post(tenant, reference) { collectionLegs(tenant, usd, amount, rate, functional) }

    private fun collectionLegs(
        tenant: JournalReversalFixture.Tenant,
        usd: UUID,
        amount: String,
        rate: String,
        functional: String,
    ) = listOf(
        kes(tenant.debitAccountId, PostingSide.DEBIT, functional),
        foreign(usd, PostingSide.CREDIT, amount, rate, functional, flagged = true),
    )

    private fun post(
        tenant: JournalReversalFixture.Tenant,
        reference: String,
        sourceId: UUID = uuidV7(),
        legs: () -> List<PostingLeg>,
    ): PostingReceipt =
        fx.inContext(tenant, MAKER) {
            postings.execute("Posting a settlement scenario's journal") {
                engine.post(request(tenant, reference, sourceId, tenant.branchId)) {
                    ResolvedLegs(legs(), null)
                }
            }
        }

    private fun request(
        tenant: JournalReversalFixture.Tenant,
        reference: String,
        sourceId: UUID,
        branchId: UUID?,
    ) = LedgerPostingRequest(
        context = AccountingContext(tenant.organisationId, branchId, MAKER),
        source =
            AccountingSourceReference(
                AccountingSourceReference.ACCOUNTING_MODULE,
                "FX_SETTLEMENT",
                sourceId,
                reference,
            ),
        eventCode = "FX_SETTLEMENT",
        entryType = JournalEntryType.MANUAL,
    )

    private fun foreign(
        account: UUID,
        side: PostingSide,
        amount: String,
        rate: String,
        functional: String,
        flagged: Boolean = false,
    ) = PostingLeg(
        account,
        side,
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
        functionalAmount = BigDecimal(functional),
        settlesAtCarrying = flagged,
    )

    private fun kes(
        account: UUID,
        side: PostingSide,
        amount: String,
    ) = PostingLeg(account, side, MonetaryAmount(BigDecimal(amount), "KES"))

    /** The tenant's `FX_REALISED` account: an income account, postable, never manual. */
    private fun realisedAccount(tenant: JournalReversalFixture.Tenant): UUID =
        chart.insertAccount(
            tenant.organisationId,
            "4990",
            accountClass = "INCOME",
            designation = "FX_REALISED",
        )

    private fun lineOf(
        journalEntryId: UUID,
        account: UUID,
    ) = dsl
        .selectFrom(JOURNAL_LINE)
        .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
        .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
        .fetchSingle()

    private fun functionalBalance(account: UUID): BigDecimal =
        dsl
            .select(DSL.coalesce(DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT), BigDecimal.ZERO))
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .fetchSingle()
            .value1()

    private fun ownBalance(account: UUID): BigDecimal =
        dsl
            .select(
                DSL.coalesce(
                    DSL.sum(
                        DSL
                            .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                            .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                    ),
                    BigDecimal.ZERO,
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .fetchSingle()
            .value1()

    private fun journalCount(organisationId: UUID): Int =
        dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
}
