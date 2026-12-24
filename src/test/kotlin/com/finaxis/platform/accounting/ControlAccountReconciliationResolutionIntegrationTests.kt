package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlAccountReconciliationFixture.Companion.MAKER
import com.finaxis.platform.accounting.ControlAccountReconciliationFixture.Companion.STRANGER
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.accounting.application.reconciliation.ResolveReconciliationCommand
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.AccountingReasonRefusals
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Resolving a reconciliation break against PostgreSQL (#46, #389): a break is signed off by a
 * different actor with a reason, a missing reason leaves a `DENIED` row, and a matched run, a plain
 * account, a missing provider and a caller without the permission are each refused.
 *
 * Split out of [ControlAccountReconciliationIntegrationTests] (#405), which keeps the proof run,
 * over the same fixture and application context.
 */
@Import(
    PostgresTestConfiguration::class,
    ControlAccountReconciliationTestProviders::class,
)
@SpringBootTest
// Makes no request; this only shares the context of
// ReconciliationApiIntegrationTests.
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ControlAccountReconciliationResolutionIntegrationTests(
    private val reconciliation: ControlAccountReconciliationService,
    private val savings: FakeSavingsLedger,
    private val dsl: DSLContext,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val schema = JournalSchemaFixture(dsl)
    private val fx =
        ControlAccountReconciliationFixture(
            dsl,
            engine,
            postings,
            reconciliation,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            schema,
        )

    /** The provider bean is shared, so one test's interleaving must not reach the next. */
    @BeforeEach
    fun resetProvider() {
        savings.reset()
    }

    @Test
    fun `a break is resolved by a different actor with a reason, and the sign-off is audited`() {
        val tenant = fx.provisionTenant("control-resolve")
        fx.post(tenant, "dep-1", "100.00")
        savings.balance = BigDecimal("-90.00")
        val broken = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }

        val self =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    fx.resolve(tenant, MAKER, broken.id, "I ran it")
                }
            }
        assertEquals(PostingErrorCodes.RECONCILIATION_SELF_RESOLUTION, self.code)

        assertFailsWith<InvalidOperationException> {
            withRequestContext {
                fx.resolve(tenant, tenant.checker, broken.id, " ")
            }
        }

        val resolved =
            withRequestContext {
                reconciliation.resolve(
                    ResolveReconciliationCommand(
                        tenant.organisationId,
                        tenant.checker,
                        broken.id,
                        "Timing: deposit posted after cut-off",
                    ),
                )
            }
        assertEquals(ReconciliationStatus.RESOLVED, resolved.status)
        assertEquals(tenant.checker, resolved.resolvedBy)
        assertNotNull(resolved.resolvedAt)

        val twice =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    fx.resolve(tenant, tenant.checker, broken.id, "Again")
                }
            }
        assertEquals(PostingErrorCodes.RECONCILIATION_NOT_A_BREAK, twice.code)

        val audit =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(AUDIT_EVENT.ACTION.eq("reconciliation.resolve"))
                .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                .fetchOne()
        assertNotNull(audit)
        assertEquals(tenant.checker, audit.actorUserId)
        // The sign-off reason is on the run row (reconciliation.view reads it there). The audit row
        // names the run and keeps neither the reason nor the break's amount (#366).
        assertNull(audit.reason)
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Timing: deposit posted after cut-off",
            broken.difference.toPlainString(),
        )
    }

    @Test
    fun `a sign-off without a reason leaves one independent DENIED row and no text`() {
        // #389: a blank sign-off reason was a plain refusal that left nothing behind.
        val tenant = fx.provisionTenant("control-resolve-denied")
        fx.post(tenant, "dep-1", "100.00")
        savings.balance = BigDecimal("-90.00")
        val broken = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { fx.resolve(tenant, tenant.checker, broken.id, "   ") }
            }

        assertEquals(PostingErrorCodes.RECONCILIATION_REASON_REQUIRED, refused.code)
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            tenant.organisationId,
            AccountingAuditActions.RECONCILIATION_RESOLVE,
            PostingErrorCodes.RECONCILIATION_REASON_REQUIRED,
            broken.id,
            broken.difference.toPlainString(),
        )
    }

    @Test
    fun `matched runs do not resolve, plain accounts do not run, a missing provider is named`() {
        val tenant = fx.provisionTenant("control-refusals")
        savings.balance = BigDecimal.ZERO
        val matched = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }

        val notBreak =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    fx.resolve(tenant, tenant.checker, matched.id, "No")
                }
            }
        assertEquals(PostingErrorCodes.RECONCILIATION_NOT_A_BREAK, notBreak.code)

        val notControl =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    reconciliation.run(fx.runCommand(tenant).copy(accountId = tenant.cashAccountId))
                }
            }
        assertEquals(PostingErrorCodes.NOT_A_CONTROL_ACCOUNT, notControl.code)

        val loans =
            schema.insertControlAccount(
                tenant.organisationId,
                "1300",
                "ASSET",
                ControlSubledgerKind.LOAN_PRINCIPAL,
            )
        val noProvider =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    reconciliation.run(fx.runCommand(tenant).copy(accountId = loans))
                }
            }
        assertEquals(PostingErrorCodes.SUBLEDGER_PROVIDER_MISSING, noProvider.code)

        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                reconciliation.run(
                    fx.runCommand(tenant).copy(actorId = STRANGER),
                )
            }
        }
        assertNull(
            dsl
                .selectFrom(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
                .fetchAny(),
            "no proof wrote a journal",
        )
    }
}
