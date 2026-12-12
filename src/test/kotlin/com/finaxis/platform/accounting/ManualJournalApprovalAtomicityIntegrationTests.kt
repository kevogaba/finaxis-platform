package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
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
 * A manual-journal approval commits its seven durable effects together or not at all, proved by a
 * failure that arrives after every one of them has been written (RUL-07).
 *
 * The proof that used to stand in `ManualJournalIntegrationTests` refused the approval at its first
 * step - a closed period, raised inside `periods.lockAndValidate`, before a journal row existed -
 * so nothing was on either side of the refusal that could disagree. A defect that put the status
 * update, the transition-log row or the audit event into a transaction of its own would have passed
 * it unchanged; only its commit half was evidence.
 *
 * The failure here is a deferred constraint trigger planted by the table owner for the length of
 * one test ([InjectedCommitFailure]). The approval's statements all succeed - the claim, the
 * journal, its lines, the gapless counter, the draft's status, the transition log and the audit
 * insert - and the **commit** raises. Whatever the transaction did is then rolled back with it, and
 * whatever it did *outside* the transaction is still there, and moves a probe.
 *
 * The trigger sits on one of two tables, and the two tests are not redundant. A write that escapes
 * into a transaction of its own commits before the outer one fails, unless it is the very write the
 * trigger is on, which then fails on its own. So `audit_event` proves that nothing but the audit
 * row escaped, and `journal_entry` proves that the audit row did not.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ManualJournalApprovalAtomicityIntegrationTests(
    private val manual: ManualJournalService,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))

    @Test
    fun `an approval whose commit fails on its audit insert leaves none of its seven effects`() {
        proveRollback("manual-commit-failure-audit") { tenant ->
            Injection(
                table = "audit_event",
                whenSql =
                    "NEW.action = 'journal.approve' AND " +
                        "NEW.organisation_id = '${tenant.organisationId}'",
            )
        }
    }

    @Test
    fun `an approval whose commit fails on its journal insert leaves none of its seven effects`() {
        proveRollback("manual-commit-failure-journal") { tenant ->
            Injection(
                table = "journal_entry",
                whenSql = "NEW.organisation_id = '${tenant.organisationId}'",
            )
        }
    }

    /**
     * The same proof for a journal that moves value between currencies (#122, ADR 0050): a USD
     * line converted at a declared rate against a KES line. Its effects are the same seven, the
     * conversion being columns of the lines already probed, so it must roll back as a whole too.
     */
    @Test
    fun `a two-currency approval whose commit fails leaves none of its seven effects`() {
        proveRollback(
            "manual-commit-failure-two-currency",
            draft = { tenant ->
                val usdCash = fx.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")
                fx
                    .createLines(
                        tenant,
                        ManualJournalFixture.MAKER,
                        listOf(
                            ManualJournalLine(
                                1,
                                usdCash,
                                PostingSide.DEBIT,
                                BigDecimal("10.00"),
                                "USD",
                                null,
                                functionalPerUnitRate = BigDecimal("129.5"),
                                functionalAmount = BigDecimal("1295.00"),
                            ),
                            ManualJournalLine(
                                2,
                                tenant.cashAccountId,
                                PostingSide.CREDIT,
                                BigDecimal("1295.00"),
                                "KES",
                                null,
                            ),
                        ),
                    ).id
            },
        ) { tenant ->
            Injection(
                table = "journal_entry",
                whenSql = "NEW.organisation_id = '${tenant.organisationId}'",
            )
        }
    }

    /** The table a deferred failure is planted on, and the rows of it that raise. */
    private class Injection(
        val table: String,
        val whenSql: String,
    )

    private fun proveRollback(
        label: String,
        draft: (ManualJournalFixture.Tenant) -> UUID = { tenant ->
            fx.create(tenant, ManualJournalFixture.MAKER, "75.00").id
        },
        injection: (ManualJournalFixture.Tenant) -> Injection,
    ) {
        val tenant = fx.provisionTenant(label)
        val draftId = draft(tenant)
        fx.submit(tenant, ManualJournalFixture.MAKER, draftId)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.manualJournalStatus(draftId),
                    FoundationAtomicityProbes.manualJournalTransitionLogRows(tenant.organisationId),
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        "journal.approve",
                        "SUCCESS",
                    ),
                ),
            )
        val before = harness.snapshot()
        val planted = injection(tenant)

        val failure =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = planted.table,
                    whenSql = planted.whenSql,
                ).use { runCatching { approve(tenant, draftId) }.exceptionOrNull() }

        // The failure is the planted one. Without this, a refusal anywhere earlier in the approval
        // would leave the probes unchanged for the wrong reason: the defect being replaced.
        assertTrue(
            generateSequence(failure) { it.cause }.any {
                it.message?.contains(InjectedCommitFailure.MARKER) == true
            },
            "the approval must have failed at the injected commit, not earlier: $failure",
        )
        assertEquals(
            before,
            harness.snapshot(),
            "a transaction that fails at commit must take every effect with it",
        )
        assertEquals(
            ManualJournalStatus.PENDING_APPROVAL,
            withRequestContext {
                manual.get(tenant.organisationId, draftId, ManualJournalFixture.MAKER)
            }.journal.status,
            "the draft is still awaiting its checker",
        )

        // The control: with the injection removed the same approval commits, and every probe moves.
        // Otherwise the rollback above could be an approval that never succeeds in this tenant.
        approve(tenant, draftId)
        val after = harness.snapshot()
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) > value },
            "every probe advanced on the one approval: $before -> $after",
        )
    }

    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        draftId: UUID,
    ) = fx.inContext(tenant, tenant.checker) {
        manual.approve(
            ManualJournalTransitionCommand(fx.context(tenant, tenant.checker), draftId),
        )
    }
}
