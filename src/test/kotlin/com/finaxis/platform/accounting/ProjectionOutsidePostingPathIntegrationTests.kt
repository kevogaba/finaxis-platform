package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A posting writes no projection row; the build that follows it does (INV-13, ADR 0027, TRK-12).
 *
 * `DailyBalanceProjectionIntegrationTests` used to carry a test of this name that wrote its
 * journals by direct insert and then said the projection probe "exists so this stays asserted". It
 * could not be: no posting ran, so an engine that wrote the projection inside the posting
 * transaction - the per-account write hotspot `gl_account_balance` was refused for - would have
 * passed it. This one posts through the engine, in the transaction the boundary owns, and reads
 * the projection probe across it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ProjectionOutsidePostingPathIntegrationTests(
    engine: PostingEngine,
    boundary: PostingTransactionBoundary,
    private val dsl: DSLContext,
    private val projection: DailyBalanceProjectionService,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
            boundary,
        )

    @Test
    fun `a posting writes no projection row, and the build that follows does`() {
        val tenant = fx.provisionTenant("projection-outside-posting")
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.glAccountDailyBalanceRows(tenant.organisationId),
                ),
            )
        val before = harness.snapshot()

        fx.postOriginal(tenant)
        val posted = harness.snapshot()

        assertEquals(before.getValue("journal_entry") + 1, posted.getValue("journal_entry"))
        assertEquals(before.getValue("journal_line") + 2, posted.getValue("journal_line"))
        assertEquals(
            before.getValue("gl_account_daily_balance"),
            posted.getValue("gl_account_daily_balance"),
            "the projection is built after the fact, never inside the posting transaction",
        )

        projection.settleDay(tenant.organisationId, tenant.businessDate)
        assertTrue(
            harness.snapshot().getValue("gl_account_daily_balance") >
                posted.getValue("gl_account_daily_balance"),
            "the build writes the rows the posting did not",
        )
    }
}
