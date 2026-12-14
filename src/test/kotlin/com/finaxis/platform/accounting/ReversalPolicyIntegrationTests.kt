package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.BreakGlassGrantFixture
import com.finaxis.platform.accounting.support.FakeProductSubledger
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What a reversal may and may not do beyond an ordinary posting, and the product-facing reversal
 * that joins a product's own transaction (#357).
 *
 * - A reversal is never dated before the journal it reverses: on the days between, the ledger
 *   would hold the correction without the error it corrects, and an as-of balance and the daily
 *   projection would both invert for those days.
 * - A journal that touched an account deactivated since can still be reversed. `V7` states an
 *   account legitimately becomes `INACTIVE` after it has lines; refusing the reversal would make
 *   the deactivation permanent for any error booked to it.
 * - `PostingService.reverseInTransaction` joins the product's transaction, so a product-driven
 *   reversal and the product's own position roll back together.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class ReversalPolicyIntegrationTests(
    private val postingService: PostingService,
    private val productTransactions: PostingTransactions,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx =
        JournalReversalFixture(dsl, engine, tenants, JournalSchemaFixture(dsl), postings)
    private val grants = BreakGlassGrantFixture(dsl)
    private val subledger = FakeProductSubledger(dsl)

    @Test
    fun `a reversal dated before its original is refused, even with break-glass authority`() {
        val tenant = monthEndTenant("reversal-date-order")
        val original = fx.postOriginal(tenant)
        // Break-glass is what admits a backdated reversal at all, so without it this would be
        // refused by the prior-period gate and prove nothing about the date order.
        grants.grantBreakGlass(tenant.organisationId, tenant.checker)

        val failure =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(
                            tenant,
                            original.journalEntryId,
                            reason = "Dated before the error",
                            dates =
                                PostingDateRequest(
                                    postingDate = tenant.businessDate.minusDays(1),
                                ),
                        ),
                    )
                }
            }

        assertEquals(PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL, failure.code)
        assertEquals(0, fx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `a reversal on its original's own posting date is admitted`() {
        val tenant = monthEndTenant("reversal-date-same")
        val original = fx.postOriginal(tenant)

        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(
                fx.command(
                    tenant,
                    original.journalEntryId,
                    reason = "Same day",
                    dates = PostingDateRequest(postingDate = tenant.businessDate),
                ),
            )
        }

        assertEquals(1, fx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `a journal touching an account deactivated since can still be reversed`() {
        val tenant = fx.provisionTenant("reversal-inactive-account")
        val original = fx.postOriginal(tenant)
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, "INACTIVE")
            .where(GL_ACCOUNT.ID.eq(tenant.debitAccountId))
            .execute()

        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(
                fx.command(tenant, original.journalEntryId, reason = "Account since retired"),
            )
        }

        assertEquals(1, fx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `an inactive account still refuses an ordinary posting`() {
        // The positive control on the test above: the relaxation is the reversal's alone.
        val tenant = fx.provisionTenant("reversal-inactive-ordinary")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, "INACTIVE")
            .where(GL_ACCOUNT.ID.eq(tenant.debitAccountId))
            .execute()

        val failure = assertFailsWith<InvalidOperationException> { fx.postOriginal(tenant) }

        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
    }

    @Test
    fun `a product-driven reversal rolls back atomically with its sub-ledger`() {
        val tenant = fx.provisionTenant("reversal-product")
        subledger.seed(tenant.organisationId)
        val original = fx.postOriginal(tenant)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        "journal.reverse",
                        "SUCCESS",
                    ),
                    subledger.probe(tenant.organisationId),
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )

        val failure =
            runCatching {
                harness.assertLeavesNoTrace(emptyMap()) {
                    fx.inContext(tenant, tenant.checker) {
                        productTransactions.execute("A withdrawal reversed by the product") {
                            subledger.move(tenant.organisationId)
                            postingService.reverseInTransaction(
                                fx.command(tenant, original.journalEntryId, reason = "Undo"),
                            )
                            error(SIMULATED)
                        }
                    }
                }
            }.exceptionOrNull()
        if (failure is AssertionError) throw failure
        assertEquals(SIMULATED, failure?.message, "the rollback must be the injected failure's")

        // And the positive twin: nothing fails, both commit.
        harness.assertLeavesNoTrace(
            mapOf(
                "posting_request" to 1L,
                "journal_entry" to 1L,
                "journal_line" to 2L,
                "reference_sequence[JOURNAL]" to 1L,
                "audit_event[journal.reverse, SUCCESS]" to 1L,
                FakeProductSubledger.PROBE_NAME to 1L,
            ),
        ) {
            fx.inContext(tenant, tenant.checker) {
                productTransactions.execute("A withdrawal reversed by the product") {
                    subledger.move(tenant.organisationId)
                    postingService.reverseInTransaction(
                        fx.command(tenant, original.journalEntryId, reason = "Undo"),
                    )
                }
            }
        }
    }

    /**
     * A tenant whose business date is the last day of its month, so a date a day earlier is still
     * inside the period the fixture opened, whatever today is.
     */
    private fun monthEndTenant(label: String): JournalReversalFixture.Tenant {
        val provisioned = fx.provisionTenant(label)
        val monthEnd =
            provisioned.businessDate.withDayOfMonth(provisioned.businessDate.lengthOfMonth())
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, monthEnd)
            .set(BUSINESS_DATE.ROW_VERSION, BUSINESS_DATE.ROW_VERSION.plus(1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(provisioned.organisationId))
            .execute()
        return provisioned.copy(businessDate = monthEnd)
    }

    private companion object {
        const val SIMULATED = "simulated product failure after the reversal was written"
    }
}
