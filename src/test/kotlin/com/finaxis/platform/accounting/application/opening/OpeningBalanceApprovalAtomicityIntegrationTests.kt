package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ManualJournalFixture
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An opening-balance approval and its reversal commit their durable effects together or not at all
 * (#520, ADR 0061 D4, RUL-07). The failure is a deferred constraint trigger planted by the table
 * owner for one test ([InjectedCommitFailure]): every statement of the act succeeds, then the
 * commit raises, and whatever the transaction wrote is rolled back with it.
 *
 * Three shapes are proved: a single-branch approval, an approval across two branches (one journal
 * per branch) and the reversal of a two-branch batch (one mirror per journal). Each has two plants,
 * on the audit row and on the journal header, so nothing escapes into a transaction of its own.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // the test wires the services and beans it drives, one each
class OpeningBalanceApprovalAtomicityIntegrationTests(
    private val preparation: OpeningBatchPreparationService,
    private val posting: OpeningBatchPostingService,
    private val boundary: PostingTransactionBoundary,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val transactionManager: PlatformTransactionManager,
    manual: com.finaxis.platform.accounting.application.manual.ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)

    /** The act under proof: the approval, or the reversal of an approved batch. */
    private enum class Act(
        val action: String,
        val statusAfter: OpeningBatchStatus,
    ) {
        APPROVE("opening_balance.approve", OpeningBatchStatus.POSTED),
        REVERSE("opening_balance.reverse", OpeningBatchStatus.REVERSED),
    }

    @Test
    fun `an approval whose commit fails on its audit insert leaves none of its effects`() {
        proveRollback(
            "opening-commit-failure-audit",
            Act.APPROVE,
            branched = false,
        ) { tenant, act ->
            auditInjection(tenant, act)
        }
    }

    @Test
    fun `an approval whose commit fails on its journal insert leaves none of its effects`() {
        proveRollback(
            "opening-commit-failure-journal",
            Act.APPROVE,
            branched = false,
        ) { tenant, _ ->
            journalInjection(tenant)
        }
    }

    @Test
    fun `an approval across two branches whose commit fails on its audit insert leaves none`() {
        proveRollback("opening-two-branch-audit", Act.APPROVE, branched = true) { tenant, act ->
            auditInjection(tenant, act)
        }
    }

    @Test
    fun `an approval across two branches whose commit fails on a journal insert leaves none`() {
        proveRollback("opening-two-branch-journal", Act.APPROVE, branched = true) { tenant, _ ->
            journalInjection(tenant)
        }
    }

    @Test
    fun `a reversal whose commit fails on its audit insert leaves the batch posted`() {
        proveRollback("opening-reverse-audit", Act.REVERSE, branched = true) { tenant, act ->
            auditInjection(tenant, act)
        }
    }

    @Test
    fun `a reversal whose commit fails on its journal insert leaves the batch posted`() {
        proveRollback("opening-reverse-journal", Act.REVERSE, branched = true) { tenant, _ ->
            journalInjection(tenant)
        }
    }

    private class Injection(
        val table: String,
        val whenSql: String,
    )

    private fun auditInjection(
        tenant: ManualJournalFixture.Tenant,
        act: Act,
    ) = Injection(
        table = "audit_event",
        whenSql =
            "NEW.action = '${act.action}' AND NEW.organisation_id = '${tenant.organisationId}'",
    )

    private fun journalInjection(tenant: ManualJournalFixture.Tenant) =
        Injection(
            table = "journal_entry",
            whenSql = "NEW.organisation_id = '${tenant.organisationId}'",
        )

    /** A reversal needs a posted batch first; its approval is the control's starting point. */
    private fun prepareReversal(
        tenant: ManualJournalFixture.Tenant,
        batchId: UUID,
        label: String,
        act: Act,
    ): UUID? {
        if (act != Act.REVERSE) {
            return null
        }
        approve(tenant, batchId)
        return fx.newAdministrator(tenant, "$label-reverser")
    }

    private fun proveRollback(
        label: String,
        act: Act,
        branched: Boolean,
        injection: (ManualJournalFixture.Tenant, Act) -> Injection,
    ) {
        val tenant = fx.provisionTenant(label)
        grantOpeningPermissions(tenant)
        val batchId = submittedBatch(tenant, branched)
        val administrator = prepareReversal(tenant, batchId, label, act)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.openingBatchInStatus(batchId, act.statusAfter.name),
                    FoundationAtomicityProbes.openingBatchTransitionLogRows(tenant.organisationId),
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        act.action,
                        "SUCCESS",
                    ),
                ),
            )
        val statusBefore = statusOf(batchId)
        val before = harness.snapshot()
        val planted = injection(tenant, act)
        val run = { runAct(act, tenant, batchId, administrator) }

        val failure =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = planted.table,
                    whenSql = planted.whenSql,
                ).use { runCatching { run() }.exceptionOrNull() }

        // Without this, a refusal earlier in the act would leave the probes unchanged for the
        // wrong reason.
        assertTrue(
            generateSequence(failure) { it.cause }.any {
                it.message?.contains(InjectedCommitFailure.MARKER) == true
            },
            "the ${act.name} must have failed at the injected commit, not earlier: $failure",
        )
        assertEquals(
            before,
            harness.snapshot(),
            "a transaction that fails at commit must take every effect with it",
        )
        assertEquals(statusBefore, statusOf(batchId))

        // The control: with the injection removed the same act commits, and every probe moves.
        run()
        val after = harness.snapshot()
        assertEquals(act.statusAfter, statusOf(batchId))
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) > value },
            "every probe advanced on the one ${act.name}: $before -> $after",
        )
    }

    private fun runAct(
        act: Act,
        tenant: ManualJournalFixture.Tenant,
        batchId: UUID,
        administrator: UUID?,
    ) {
        when (act) {
            Act.APPROVE -> approve(tenant, batchId)
            Act.REVERSE -> reverse(tenant, checkNotNull(administrator), batchId)
        }
    }

    private fun grantOpeningPermissions(tenant: ManualJournalFixture.Tenant) {
        for (actor in listOf(tenant.maker, tenant.checker)) {
            fx.grantDirectly(
                tenant.organisationId,
                actor,
                AccountingPermissions.OPENING_BALANCE_PREPARE,
            )
            fx.grantDirectly(
                tenant.organisationId,
                actor,
                AccountingPermissions.OPENING_BALANCE_APPROVE,
            )
        }
    }

    /**
     * A submitted batch: one balanced cash and equity pair in head office, or, when [branched], a
     * balanced pair in each of two branches (one journal per branch; each branch balances on its
     * own, so the inter-branch account is present but carries no leg). A batch that spans branches
     * needs the tenant's ACTIVE inter-branch account, which the validator checks at submission.
     */
    private fun submittedBatch(
        tenant: ManualJournalFixture.Tenant,
        branched: Boolean,
    ): UUID {
        val equity = fx.manualAccount(tenant.organisationId, "3010", "EQUITY")
        if (branched) {
            val interBranch = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
            dsl
                .update(GL_ACCOUNT)
                .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
                .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
                .where(GL_ACCOUNT.ID.eq(interBranch))
                .execute()
        }
        val lines =
            if (branched) {
                val branchA = schema.insertBranch(tenant.organisationId, "BRA")
                val branchB = schema.insertBranch(tenant.organisationId, "BRB")
                listOf(
                    line(1, tenant.cashAccountId, PostingSide.DEBIT, "100.00", branchA),
                    line(2, equity, PostingSide.CREDIT, "100.00", branchA),
                    line(3, tenant.cashAccountId, PostingSide.DEBIT, "40.00", branchB),
                    line(4, equity, PostingSide.CREDIT, "40.00", branchB),
                )
            } else {
                listOf(
                    line(1, tenant.cashAccountId, PostingSide.DEBIT, "75.00", null),
                    line(2, equity, PostingSide.CREDIT, "75.00", null),
                )
            }
        return fx.inContext(tenant, tenant.maker) {
            val context = AccountingContext(tenant.organisationId, null, tenant.maker)
            val draft = preparation.create(context, null, "Migration")
            val withLines = preparation.replaceLines(context, draft.id, lines, draft.rowVersion)
            preparation.submit(context, withLines.id).id
        }
    }

    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        batchId: UUID,
    ) = boundary.execute("opening approve") {
        fx.inContext(tenant, tenant.checker) {
            posting.approve(
                AccountingContext(tenant.organisationId, null, tenant.checker),
                batchId,
                reason = null,
            )
        }
    }

    private fun reverse(
        tenant: ManualJournalFixture.Tenant,
        administrator: UUID,
        batchId: UUID,
    ) = boundary.execute("opening reverse") {
        fx.inContext(tenant, administrator) {
            posting.reverse(
                AccountingContext(tenant.organisationId, null, administrator),
                batchId,
                "Figures restated",
            )
        }
    }

    private fun statusOf(batchId: UUID): OpeningBatchStatus {
        val value =
            dsl
                .select(com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH.STATUS)
                .from(com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH)
                .where(
                    com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH.ID
                        .eq(batchId),
                ).fetchOne(com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH.STATUS)
        return OpeningBatchStatus.valueOf(checkNotNull(value) { "the batch exists" })
    }

    private fun line(
        number: Int,
        accountId: UUID,
        side: PostingSide,
        amount: String,
        branchId: UUID?,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = accountId,
        branchId = branchId,
        branchUnresolved = false,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = "KES",
        exchangeRate = null,
        subledgerItemCount = null,
    )
}
