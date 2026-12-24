package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlAccountReconciliationFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ListReconciliationRunsQuery
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import io.micrometer.core.instrument.MeterRegistry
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

/**
 * Control accounts and the GL-to-subledger proof against PostgreSQL (#46).
 *
 * No product module exists, so the subsidiary ledger is a test [SubledgerProofProvider] bean whose
 * answer each test sets - which is exactly the seam a real savings module will implement, and
 * proves the reconciliation reaches it only through the public port.
 *
 * This class holds the proof run and the evidence it records; the rest of the original suite is in
 * [ControlAccountClassificationIntegrationTests], [ControlAccountProofSnapshotIntegrationTests]
 * and [ControlAccountReconciliationResolutionIntegrationTests], over one shared fixture
 * ([ControlAccountReconciliationFixture]).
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
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class ControlAccountReconciliationIntegrationTests(
    private val reconciliation: ControlAccountReconciliationService,
    private val savings: FakeSavingsLedger,
    private val meters: MeterRegistry,
    private val dsl: DSLContext,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        ControlAccountReconciliationFixture(
            dsl,
            engine,
            postings,
            reconciliation,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )

    /** The provider bean is shared, so one test's interleaving must not reach the next. */
    @BeforeEach
    fun resetProvider() {
        savings.reset()
    }

    @Test
    fun `a manual run records trigger manual and the status it was given`() {
        val tenant = fx.provisionTenant("control-manual-meter")
        fx.post(tenant, "dep-1", "1000.00")
        val matchedBefore = manualRuns("matched")
        val breakBefore = manualRuns("break")

        savings.balance = BigDecimal("-1000.00")
        withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        savings.balance = BigDecimal("-900.00")
        withRequestContext { reconciliation.run(fx.runCommand(tenant)) }

        assertEquals(matchedBefore + 1, manualRuns("matched"))
        assertEquals(breakBefore + 1, manualRuns("break"))
    }

    /** The manual reconciliation runs of [status], as the meter counts them. */
    private fun manualRuns(status: String): Double =
        meters
            .find("finaxis.accounting.reconciliation.runs")
            .tags("trigger", "manual", "status", status)
            .counter()
            ?.count() ?: 0.0

    @Test
    fun `a matching proof and a break are deterministic and recorded as evidence`() {
        val tenant = fx.provisionTenant("control-proof")
        // Two deposits of 600 and 400 credited to the control account: the GL says -1000.
        fx.post(tenant, "dep-1", "600.00")
        fx.post(tenant, "dep-2", "400.00")
        val journalRows = fx.ledgerRows(tenant)

        savings.balance = BigDecimal("-1000.00")
        val matched = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals(ReconciliationStatus.MATCHED, matched.status)
        assertEquals(BigDecimal("-1000.000000"), matched.glBalance)
        assertEquals(BigDecimal("-1000.000000"), matched.subledgerBalance)
        assertEquals(BigDecimal.ZERO.setScale(6), matched.difference)
        assertEquals("savings-fake", matched.provider)
        // JSONB round-trips the count as a plain number, so compare its value, not its boxing.
        assertEquals(2, (matched.detail["positionCount"] as Number).toInt())

        savings.balance = BigDecimal("-950.00")
        val broken = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals(ReconciliationStatus.BREAK, broken.status)
        assertEquals(BigDecimal("-50.000000"), broken.difference)

        // Repeatable: the same scope and date, the same two numbers.
        val again = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals(broken.glBalance, again.glBalance)
        assertEquals(broken.subledgerBalance, again.subledgerBalance)

        // SEC-01: a 50.00 break is a break. There is no tolerance a caller can supply, so a maker
        // cannot turn it into MATCHED evidence; exact equality is the default, and the row says so.
        assertEquals(BigDecimal.ZERO.setScale(6), broken.tolerance)
        assertEquals("EXACT", broken.detail["toleranceSource"])

        assertEquals(journalRows, fx.ledgerRows(tenant), "reconciliation never touches a journal")
        val page =
            withRequestContext {
                reconciliation.listRuns(
                    ListReconciliationRunsQuery(
                        tenant.organisationId,
                        MAKER,
                        tenant.controlAccountId,
                        pageSize = 3,
                    ),
                )
            }
        assertEquals(3, page.items.size)
        assertNotNull(page.nextCursor)
    }

    /**
     * ADR 0050: a control account is in the functional currency, and the proof compares its
     * functional balance; a deposit taken in USD into a USD cash account and credited to the
     * control account at its functional value is proven exactly like a KES one.
     */
    @Test
    fun `a two-currency deposit is proven on the control account's functional balance`() {
        val tenant = fx.provisionTenant("control-two-currency")
        val usdCash =
            JournalSchemaFixture(
                dsl,
            ).insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        fx.postLegs(
            tenant,
            "dep-usd-1",
            listOf(
                PostingLeg(
                    usdCash,
                    PostingSide.DEBIT,
                    MonetaryAmount(BigDecimal("100.00"), "USD"),
                    functionalPerUnitRate = BigDecimal("129.5"),
                    functionalAmount = BigDecimal("12950.00"),
                ),
                PostingLeg(
                    tenant.controlAccountId,
                    PostingSide.CREDIT,
                    MonetaryAmount(BigDecimal("12950.00"), "KES"),
                    subledgerReference = "SAV-0001",
                ),
            ),
        )

        savings.balance = BigDecimal("-12950.00")
        val matched = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }

        assertEquals(ReconciliationStatus.MATCHED, matched.status)
        assertEquals(BigDecimal("-12950.000000"), matched.glBalance)
        assertEquals("KES", savings.lastQuery?.currencyCode, "the provider is asked in KES")

        savings.balance = BigDecimal("-100.00")
        val broken = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals(
            ReconciliationStatus.BREAK,
            broken.status,
            "a sub-ledger answering in the USD amount is a break, never a match",
        )
    }

    @Test
    fun `provider detail that is free text is refused and no evidence row is written`() {
        val tenant = fx.provisionTenant("control-detail")
        fx.post(tenant, "dep-1", "600.00")
        savings.balance = BigDecimal("-600.00")
        savings.detail = mapOf("newestHolder" to "Wanjiru Kamau, plot 77")

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
            }

        assertEquals(PostingErrorCodes.SUBLEDGER_DETAIL_INVALID, refused.code)
        assertEquals(
            0,
            dsl.fetchCount(
                CONTROL_ACCOUNT_RECONCILIATION_RUN,
                CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID.eq(tenant.organisationId),
            ),
            "a proof whose provider broke the detail contract is evidence of nothing",
        )

        // The same proof with detail inside the contract is recorded, detail and all.
        savings.detail = mapOf("newestPosition" to "SAV-0002", "dormantCount" to 3)
        val run = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals("SAV-0002", run.detail["newestPosition"])
        assertEquals(3, (run.detail["dormantCount"] as Number).toInt())
    }

    @Test
    fun `as-of and branch scope bound the proof`() {
        val tenant = fx.provisionTenant("control-scope")
        fx.post(tenant, "dep-1", "300.00")

        savings.balance = BigDecimal.ZERO
        val beforeAnyPosting =
            withRequestContext {
                reconciliation.run(fx.runCommand(tenant, asOf = tenant.businessDate.minusDays(1)))
            }
        assertEquals(BigDecimal.ZERO.setScale(6), beforeAnyPosting.glBalance)
        assertEquals(ReconciliationStatus.MATCHED, beforeAnyPosting.status)

        savings.balance = BigDecimal("-300.00")
        val branchScoped =
            withRequestContext {
                reconciliation.run(fx.runCommand(tenant, branchId = tenant.branchId))
            }
        assertEquals(BigDecimal("-300.000000"), branchScoped.glBalance)
        assertEquals(tenant.branchId, branchScoped.branchId)
    }

    @Test
    fun `a scope naming a branch of another organisation is refused before either side is read`() {
        val tenant = fx.provisionTenant("control-branch-scope")
        val elsewhere = fx.provisionTenant("control-branch-other")
        savings.balance = BigDecimal.ZERO
        val runsBefore = fx.runRowCount(tenant)

        val unknown =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    reconciliation.run(fx.runCommand(tenant, branchId = elsewhere.branchId))
                }
            }
        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, unknown.code)

        val absent =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    reconciliation.run(
                        fx.runCommand(tenant, branchId = uuidV7()),
                    )
                }
            }
        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, absent.code)

        // Refused up front, so nothing was computed, no provider was asked about a scope that does
        // not exist, and no half-formed evidence reached the table.
        assertEquals(runsBefore, fx.runRowCount(tenant))
    }

    @Test
    fun `a proof of a future date is refused before either ledger is read`() {
        val tenant = fx.provisionTenant("recon-future")

        val future =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    reconciliation.run(
                        fx.runCommand(tenant).copy(asOfDate = tenant.businessDate.plusDays(1)),
                    )
                }
            }
        assertEquals(PostingErrorCodes.RECONCILIATION_DATE_IN_FUTURE, future.code)
        assertEquals(
            emptyList(),
            withRequestContext {
                reconciliation
                    .listRuns(
                        ListReconciliationRunsQuery(
                            tenant.organisationId,
                            MAKER,
                            tenant.controlAccountId,
                        ),
                    ).items
            },
            "a refused proof records no evidence",
        )
    }
}
