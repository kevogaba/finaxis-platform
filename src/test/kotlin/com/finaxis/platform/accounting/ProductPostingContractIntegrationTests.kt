package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.support.FakeProductSubledger
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.io.IOException
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The posting contract as a product module meets it, before any product module exists (#357).
 *
 * Every scenario enters through [PostingTransactions], the one entry a product module has, and
 * moves a [FakeProductSubledger] beside the journal, so what is proved is the product's view: its
 * position and the ledger move together or not at all, a duplicate request moves its position once,
 * a faithful retry is answered with the original receipt however far the business day has moved,
 * and accounting's own source namespace is not the product's to claim.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ProductPostingContractIntegrationTests(
    private val postingTransactions: PostingTransactions,
    private val postingService: PostingService,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    engine: PostingEngine,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val posting =
        PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)

    private val subledger = FakeProductSubledger(dsl)

    /**
     * Spring rolls back on an unchecked exception and *commits* on a checked one unless told
     * otherwise, and Kotlin lets a product's lambda throw `IOException` without declaring it.
     * Before #357 this committed the journal and the product's partial write, and then rethrew.
     */
    @Test
    fun `a checked exception from the unit of work leaves every probe unchanged`() {
        val tenant = productTenant("contract-checked")
        val harness = harness(tenant)

        val failure =
            runCatching {
                harness.assertLeavesNoTrace(emptyMap()) {
                    posting.inContext(tenant) {
                        postingTransactions.execute("A deposit whose product step fails") {
                            subledger.move(tenant.organisationId)
                            posting.post(tenant, reference = "dep-checked")
                            throw IOException(SIMULATED)
                        }
                    }
                }
            }.exceptionOrNull()

        val thrown = assertNotNull(failure, "the checked exception must reach the caller")
        if (thrown is AssertionError) throw thrown
        val causes = generateSequence(thrown) { it.cause }
        assertTrue(
            causes.any { it is IOException && it.message == SIMULATED },
            "the caller must see the product's own failure, not another: $thrown",
        )
    }

    /**
     * The duplicate-request scenario every product module inherits from the fixture: the product
     * moves its position only when the receipt says the journal is new.
     */
    @Test
    fun `a duplicate client request moves the product sub-ledger exactly once`() {
        val tenant = productTenant("contract-duplicate")

        harness(tenant).assertDuplicateAppliesOnce(
            mapOf(
                "posting_request" to 1L,
                "journal_entry" to 1L,
                "journal_line" to 2L,
                "reference_sequence[JOURNAL]" to 1L,
                FakeProductSubledger.PROBE_NAME to 1L,
            ),
        ) { depositOnce(tenant, "dep-duplicate") }
    }

    /**
     * A retry the next morning - a job-queue retry, an outbox redelivery - names no dates, as the
     * first attempt did not. The fingerprint is of what the caller asserted, so it still matches.
     */
    @Test
    fun `a default-dated retry after the business date advanced returns the original receipt`() {
        val tenant = productTenant("contract-advance")
        val first = depositOnce(tenant, "dep-advance")

        advanceBusinessDate(tenant)
        val retried = depositOnce(tenant, "dep-advance")

        assertEquals(first.copy(replayed = true), retried)
        assertEquals(1, journals(tenant))
        assertEquals(2L, subledger.probe(tenant.organisationId).countRows(dsl))
    }

    /** The open-day gate is a question about a new posting, never about one already recorded. */
    @Test
    fun `a retry after close-of-business started returns the original receipt`() {
        val tenant = productTenant("contract-cob")
        val first = depositOnce(tenant, "dep-cob")

        startCob(tenant)
        val retried = depositOnce(tenant, "dep-cob")

        assertEquals(first.copy(replayed = true), retried)
        assertEquals(1, journals(tenant))
    }

    /**
     * Accounting names its own postings `accounting`: `reversal:<journal>` and
     * `manual-journal:<id>`. A product that claimed that module could pre-claim a reversal's key
     * and make the only correction path for a journal fail for good.
     */
    @Test
    fun `accounting's own source module is refused to a product caller`() {
        val tenant = productTenant("contract-reserved")

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                posting.inContext(tenant) {
                    postingTransactions.execute("A product claiming accounting's namespace") {
                        postingService.post(
                            PostFinancialFactsCommand(
                                context = posting.context(tenant),
                                source =
                                    AccountingSourceReference(
                                        sourceModule = AccountingSourceReference.ACCOUNTING_MODULE,
                                        sourceType = "JOURNAL_REVERSAL",
                                        sourceId = uuidV7(),
                                        idempotencyKey = "reversal:${uuidV7()}",
                                    ),
                                intent =
                                    PostingIntent.Facts(
                                        eventCode = "SAVINGS_DEPOSIT",
                                        facts =
                                            listOf(
                                                FinancialFact(
                                                    "AMOUNT",
                                                    MonetaryAmount(BigDecimal("1.00"), "KES"),
                                                ),
                                            ),
                                    ),
                            ),
                        )
                    }
                }
            }

        assertEquals(PostingErrorCodes.SOURCE_MODULE_RESERVED, failure.code)
        assertEquals(0, journals(tenant))
    }

    /**
     * One product deposit: post, then move the position only when the journal is new. This is the
     * pattern `PostingTransactions` documents for a mutation that has no durable source reference
     * of its own to be conditional on.
     */
    private fun depositOnce(
        tenant: Tenant,
        reference: String,
    ): PostingReceipt =
        posting.inContext(tenant) {
            postingTransactions.execute("A product deposit") {
                posting.post(tenant, reference = reference).also { receipt ->
                    if (!receipt.replayed) {
                        subledger.move(tenant.organisationId)
                    }
                }
            }
        }

    private fun productTenant(label: String): Tenant =
        posting.provisionTenant(label).also { subledger.seed(it.organisationId) }

    private fun harness(tenant: Tenant) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                subledger.probe(tenant.organisationId),
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    /** Moves the day on, as `advance` would, written straight to the row. */
    private fun advanceBusinessDate(tenant: Tenant) {
        val updated =
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, tenant.businessDate.plusDays(1))
                .set(BUSINESS_DATE.ROW_VERSION, BUSINESS_DATE.ROW_VERSION.plus(1))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
                .execute()
        assertEquals(1, updated)
    }

    /** Commits `OPEN -> CLOSING`, as `startCob` would, written straight to the row. */
    private fun startCob(tenant: Tenant) {
        val updated =
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.STATUS, "CLOSING")
                .set(BUSINESS_DATE.CURRENT_COB_DATE, BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .set(BUSINESS_DATE.ROW_VERSION, BUSINESS_DATE.ROW_VERSION.plus(1))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
                .execute()
        assertEquals(1, updated)
    }

    private fun journals(tenant: Tenant): Int =
        dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val SIMULATED = "simulated product failure after the posting"
    }
}
