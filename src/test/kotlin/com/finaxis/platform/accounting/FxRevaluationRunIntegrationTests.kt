package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationCloseCheck
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationService
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_LINE
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The period-end revaluation run against PostgreSQL through the production engine (#445, ADR 0055
 * decisions 1, 5, 6, 7 and 8): the roll-forward at the approved closing rate, the journal it
 * posts per branch scope, the evidence it writes, the readiness check that recomputes it, and the
 * atomicity of all of it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList", "TooManyFunctions")
class FxRevaluationRunIntegrationTests(
    engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val postingService: PostingService,
    rates: ExchangeRateService,
    private val revaluations: FxRevaluationService,
    private val closeCheck: FxRevaluationCloseCheck,
    private val lifecycle: FiscalPeriodLifecycleService,
    private val queries: FiscalCalendarQueryService,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)
    private val fixture =
        FxRevaluationRunFixture(
            dsl,
            engine,
            postings,
            rates,
            revaluations,
            JournalReversalFixture(dsl, engine, tenants, schema, postings),
            tenants,
            schema,
            chart,
        )

    @Test
    fun `a rising rate on an asset debits it and credits the revaluation account`() {
        val s = fixture.scenario("fx-run-rise")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")

        val result = fixture.run(s)

        assertEquals(1, result.run.linesConsidered)
        assertEquals(1, result.run.linesAdjusted)
        assertEquals(1, result.run.journalsPosted)
        assertEquals(1, result.run.runNumber)
        assertEquals(s.periodEnd, result.run.revaluationDate)
        val line = result.lines.single()
        assertDecimal("100", line.foreignBalance)
        assertDecimal("13000", line.functionalBalance)
        assertDecimal("13200", line.targetFunctional)
        assertDecimal("200", line.adjustmentFunctional)
        assertDecimal("132", line.closingRate)
        val journal = requireNotNull(line.journalEntryId)
        assertEquals("REVALUATION", entryType(journal))
        assertEquals(s.periodEnd, postingDate(journal))
        assertEquals("DEBIT", lineOf(journal, s.usdAsset).direction)
        assertDecimal("0", requireNotNull(lineOf(journal, s.usdAsset).amount))
        val counter = lineOf(journal, requireNotNull(s.revaluationAccount))
        assertEquals("CREDIT", counter.direction)
        assertDecimal("200", requireNotNull(counter.functionalAmount))
        assertEquals(1, auditRows(s, "SUCCESS"))
        val metadata =
            dsl
                .select(AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(s.organisationId))
                .and(AUDIT_EVENT.ACTION.eq("fx_revaluation.run"))
                .fetchSingle()
                .value1()
                ?.data()
                .orEmpty()
        assertTrue("linesAdjusted" in metadata && "13200" !in metadata && "rate" !in metadata)
    }

    @Test
    fun `a falling rate on a liability is a gain, debiting the liability`() {
        val s = fixture.scenario("fx-run-fall")
        fixture.post(s, s.usdLiability, PostingSide.CREDIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "128")

        val result = fixture.run(s)

        val line = result.lines.single()
        assertDecimal("-100", line.foreignBalance)
        assertDecimal("-13000", line.functionalBalance)
        assertDecimal("-12800", line.targetFunctional)
        assertDecimal("200", line.adjustmentFunctional)
        val journal = requireNotNull(line.journalEntryId)
        assertEquals("DEBIT", lineOf(journal, s.usdLiability).direction)
        assertEquals("CREDIT", lineOf(journal, s.revaluationAccount!!).direction)
    }

    @Test
    fun `a partial settlement revalues what is left`() {
        val s = fixture.scenario("fx-run-partial")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.post(s, s.usdAsset, PostingSide.CREDIT, "40.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")

        val line = fixture.run(s).lines.single()

        assertDecimal("60", line.foreignBalance)
        assertDecimal("7800", line.functionalBalance)
        assertDecimal("7920", line.targetFunctional)
        assertDecimal("120", line.adjustmentFunctional)
    }

    @Test
    fun `a position closed to zero is cleared of its functional residue`() {
        val s = fixture.scenario("fx-run-zero")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.post(s, s.usdAsset, PostingSide.CREDIT, "100.00", "132")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "135")

        val line = fixture.run(s).lines.single()

        assertDecimal("0", line.foreignBalance)
        assertDecimal("-200", line.functionalBalance)
        assertDecimal("0", line.targetFunctional)
        assertDecimal("200", line.adjustmentFunctional)
    }

    @Test
    fun `an account and branch with no position is not considered, and a run then is current`() {
        val s = fixture.scenario("fx-run-none")
        fixture.endPeriod(s)

        val result = fixture.run(s)

        assertEquals(0, result.run.linesConsidered)
        assertEquals(0, result.run.journalsPosted)
        assertEquals(0, journalCount(s, "REVALUATION"))
        assertEquals(0, requireCurrent(s), "not applicable without a foreign position")
    }

    @Test
    fun `a backdated posting after a run blocks readiness until a repeat posts the difference`() {
        val s = fixture.scenario("fx-run-backdated")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        fixture.run(s)
        assertEquals(1, requireCurrent(s), "a run leaves the period current")

        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "10.00", "131")
        assertEquals(
            PostingErrorCodes.FX_REVALUATION_NOT_CURRENT,
            assertFailsWith<ApplicationException> { requireCurrent(s) }.code,
        )

        val repeat = fixture.run(s)

        assertEquals(2, repeat.run.runNumber)
        val line = repeat.lines.single()
        assertDecimal("110", line.foreignBalance)
        assertDecimal("14510", line.functionalBalance)
        assertDecimal("14520", line.targetFunctional)
        assertDecimal("10", line.adjustmentFunctional)
        assertEquals(2, journalCount(s, "REVALUATION"))
        assertEquals(1, requireCurrent(s))
    }

    @Test
    fun `a repeat run over an unchanged ledger posts nothing`() {
        val s = fixture.scenario("fx-run-repeat")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        fixture.run(s)
        val harness = harness(s)

        harness.assertLeavesNoTrace(
            mapOf("fx_revaluation_run" to 1L, "fx_revaluation_line" to 1L, "audit" to 1L),
        ) { fixture.run(s) }

        assertEquals(1, journalCount(s, "REVALUATION"))
        val second =
            dsl
                .selectFrom(
                    FX_REVALUATION_RUN,
                ).where(runsOf(s))
                .orderBy(FX_REVALUATION_RUN.RUN_NUMBER)
        assertEquals(listOf(1, 0), second.fetch(FX_REVALUATION_RUN.JOURNALS_POSTED))
    }

    @Test
    fun `reversing a run's journal makes the period stale again`() {
        val s = fixture.scenario("fx-run-reversal")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        val journal =
            requireNotNull(
                fixture
                    .run(s)
                    .lines
                    .single()
                    .journalEntryId,
            )

        fixture.fx.inContext(s.tenant, s.second) {
            postingService.reverse(
                fixture.fx.command(
                    s.tenant,
                    journal,
                    "Rate corrected",
                    PostingDateRequest(postingDate = s.periodEnd),
                ),
            )
        }

        assertEquals(
            PostingErrorCodes.FX_REVALUATION_NOT_CURRENT,
            assertFailsWith<ApplicationException> { requireCurrent(s) }.code,
        )
        assertEquals(1, fixture.run(s).run.linesAdjusted, "a repeat run posts it again")
        assertEquals(1, requireCurrent(s))
    }

    @Test
    fun `the head office series and each branch are revalued as scopes of their own`() {
        val s = fixture.scenario("fx-run-scopes")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "50.00", "130", branchId = null)
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")

        val result = fixture.run(s)

        assertEquals(2, result.run.linesAdjusted)
        assertEquals(2, result.run.journalsPosted, "one journal per branch scope")
        assertEquals(
            setOf(s.tenant.branchId, null),
            result.lines.map { it.branchId }.toSet(),
        )
        assertDecimal(
            "100",
            result.lines.single { it.branchId == s.tenant.branchId }.foreignBalance,
        )
        assertDecimal("50", result.lines.single { it.branchId == null }.foreignBalance)
    }

    @Test
    fun `a missing closing rate refuses the run and the close, writing nothing`() {
        val s = fixture.scenario("fx-run-no-rate")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        val harness = harness(s)

        harness.assertLeavesNoTrace(emptyMap()) {
            val refused = assertFailsWith<ApplicationException> { fixture.run(s) }
            assertEquals(PostingErrorCodes.FX_REVALUATION_CLOSING_RATE_MISSING, refused.code)
            assertTrue("USD" in refused.safeDetail && "130" !in refused.safeDetail)
        }
        assertEquals(
            PostingErrorCodes.FX_REVALUATION_CLOSING_RATE_MISSING,
            assertFailsWith<ApplicationException> { requireCurrent(s) }.code,
        )
    }

    @Test
    fun `a tenant with an adjustment and no revaluation account is refused whole`() {
        val s = fixture.scenario("fx-run-no-account", withAccount = false)
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")

        harness(s).assertLeavesNoTrace(emptyMap()) {
            assertEquals(
                PostingErrorCodes.FX_REVALUATION_ACCOUNT_MISSING,
                assertFailsWith<ApplicationException> { fixture.run(s) }.code,
            )
        }
    }

    @Test
    fun `a closed, locked, future or unended period is refused`() {
        val s = fixture.scenario("fx-run-states")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.approveClosing(s, "132")
        fixture.beforePeriodEnd(s)

        assertEquals(
            PostingErrorCodes.FX_REVALUATION_PERIOD_NOT_ENDED,
            assertFailsWith<ApplicationException> { fixture.run(s) }.code,
        )
        fixture.endPeriod(s)
        mapOf(
            "CLOSED" to PostingErrorCodes.PERIOD_CLOSED,
            "LOCKED" to PostingErrorCodes.PERIOD_LOCKED,
            "FUTURE" to PostingErrorCodes.PERIOD_NOT_YET_OPEN,
        ).forEach { (status, code) ->
            fixture.fx.setPeriodStatus(s.tenant, status)
            assertEquals(code, assertFailsWith<ApplicationException> { fixture.run(s) }.code)
        }
        assertEquals(0, journalCount(s, "REVALUATION"))
    }

    @Test
    fun `an unknown period is a 404 and another tenant's period reads as unknown`() {
        val s = fixture.scenario("fx-run-unknown")
        val other = fixture.scenario("fx-run-other")
        fixture.endPeriod(s)

        val unknown =
            assertFailsWith<ApplicationException> {
                fixture.fx.atTenantLevel(s.tenant, s.admin) {
                    postings.execute("Running a revaluation") {
                        revaluations.runInTransaction(
                            fixture.command(s).copy(fiscalPeriodId = other.tenant.periodId),
                        )
                    }
                }
            }
        assertEquals(PostingErrorCodes.PERIOD_NOT_FOUND, unknown.code)
    }

    @Test
    fun `the run needs fx_revaluation_run with its views, and the preview needs the view`() {
        val s = fixture.scenario("fx-run-permissions")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        val viewer = fixture.fx.newChecker("viewer-${UUID.randomUUID()}")
        tenants.grantTenantPermissionsExactly(
            s.organisationId,
            viewer,
            AccountingPermissions.FX_REVALUATION_VIEW,
            AccountingPermissions.GL_ACCOUNT_VIEW,
            AccountingPermissions.JOURNAL_VIEW,
        )
        val stranger = fixture.fx.newChecker("stranger-${UUID.randomUUID()}")
        tenants.grantTenantPermissionsExactly(s.organisationId, stranger)

        val refusal =
            assertFailsWith<MissingPermissionException> { fixture.run(s, actor = viewer) }
        assertTrue(AccountingPermissions.FX_REVALUATION_RUN in refusal.safeDetail)
        assertEquals(0, journalCount(s, "REVALUATION"))
        assertFailsWith<MissingPermissionException> {
            fixture.fx.atTenantLevel(s.tenant, stranger) {
                revaluations.preview(fixture.command(s, stranger))
            }
        }
        val preview =
            fixture.fx.atTenantLevel(s.tenant, viewer) {
                revaluations.preview(fixture.command(s, viewer))
            }
        assertEquals(1, preview.plan.adjustments.size)
        assertDecimal(
            "200",
            preview.plan.adjustments
                .single()
                .adjustment!!,
        )
        assertEquals(0, journalCount(s, "REVALUATION"), "a preview writes nothing")
    }

    @Test
    fun `a run commits its journal, evidence and audit together, or none of them`() {
        val s = fixture.scenario("fx-run-atomic")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        val harness = harness(s)

        // The journal fails after the run's evidence row was inserted: the tenant's revaluation
        // account is no longer designated, so the run refuses, and nothing it wrote survives.
        val counter = requireNotNull(s.revaluationAccount)
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, null as String?)
            .where(GL_ACCOUNT.ID.eq(counter))
            .execute()
        harness.assertLeavesNoTrace(emptyMap()) {
            assertEquals(
                PostingErrorCodes.FX_REVALUATION_ACCOUNT_MISSING,
                assertFailsWith<ApplicationException> { fixture.run(s) }.code,
            )
        }
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_REVALUATION")
            .where(GL_ACCOUNT.ID.eq(counter))
            .execute()

        harness.assertLeavesNoTrace(
            mapOf(
                "fx_revaluation_run" to 1L,
                "fx_revaluation_line" to 1L,
                "audit" to 1L,
                "posting_request" to 1L,
                "journal_entry" to 1L,
                "journal_line" to 2L,
                "reference_sequence[JOURNAL]" to 1L,
            ),
        ) { fixture.run(s) }
    }

    @Test
    fun `a period with a stale foreign position does not close until it is revalued`() {
        val s = fixture.scenario("fx-run-close")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        val key = FiscalPeriodKey(s.organisationId, s.tenant.periodId)

        val refused = assertFailsWith<ApplicationException> { closePeriod(s, key) }
        assertEquals(PostingErrorCodes.FX_REVALUATION_NOT_CURRENT, refused.code)
        assertEquals("OPEN", statusOf(s))

        fixture.run(s)
        closePeriod(s, key)

        assertEquals("CLOSED", statusOf(s))
        val evidence = requireNotNull(withRequestContext { queries.closeEvidence(key, s.admin) })
        assertEquals(1, evidence.accountsRevalued)
    }

    @Test
    fun `a period with no foreign position closes with nothing revalued`() {
        val s = fixture.scenario("fx-run-close-none")
        fixture.endPeriod(s)
        val key = FiscalPeriodKey(s.organisationId, s.tenant.periodId)

        closePeriod(s, key)

        val evidence = requireNotNull(withRequestContext { queries.closeEvidence(key, s.admin) })
        assertEquals(0, evidence.accountsRevalued)
    }

    @Test
    fun `a foreign control account is revalued with no sub-ledger reference on the line`() {
        val s = fixture.scenario("fx-run-control")
        val control =
            chart.insertAccount(
                s.organisationId,
                "1030",
                accountClass = "ASSET",
                currencyCode = "USD",
                controlKind = "LOAN_PRINCIPAL",
                isMonetary = true,
            )
        fixture.post(s, control, PostingSide.DEBIT, "100.00", "130", subledgerReference = "loan-1")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")

        val line = fixture.run(s).lines.single()

        assertDecimal("200", line.adjustmentFunctional)
        val revalued = lineOf(requireNotNull(line.journalEntryId), control)
        assertDecimal("0", requireNotNull(revalued.amount))
        assertEquals(null, revalued.subledgerReference)
        assertEquals(1, requireCurrent(s))
    }

    @Test
    fun `an account deactivated after the period ended is still revalued`() {
        val s = fixture.scenario("fx-run-inactive")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, "INACTIVE")
            .where(GL_ACCOUNT.ID.eq(s.usdAsset))
            .execute()

        val line = fixture.run(s).lines.single()

        assertEquals(s.usdAsset, line.accountId)
        assertDecimal("200", line.adjustmentFunctional)
        assertEquals(1, requireCurrent(s))
        closePeriod(s, FiscalPeriodKey(s.organisationId, s.tenant.periodId))
        assertEquals("CLOSED", statusOf(s))
    }

    @Test
    fun `a closed branch with a position is revalued, and still refuses ordinary posts`() {
        val s = fixture.scenario("fx-run-branch")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "CLOSED")
            .set(BRANCH.CLOSED_ON, s.periodEnd)
            .set(BRANCH.ROW_VERSION, BRANCH.ROW_VERSION.plus(1))
            .where(BRANCH.ID.eq(s.tenant.branchId))
            .execute()

        val ordinary =
            assertFailsWith<ApplicationException> {
                fixture.post(s, s.usdAsset, PostingSide.DEBIT, "1.00", "130")
            }
        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, ordinary.code)

        val line = fixture.run(s).lines.single()

        assertEquals(s.tenant.branchId, line.branchId)
        assertDecimal("200", line.adjustmentFunctional)
        assertEquals(1, requireCurrent(s))
    }

    // ---- helpers ----------------------------------------------------------------------------

    private fun harness(s: FxRevaluationRunFixture.Scenario) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("fx_revaluation_run") {
                    it
                        .fetchCount(
                            FX_REVALUATION_RUN,
                            FX_REVALUATION_RUN.ORGANISATION_ID.eq(s.organisationId),
                        ).toLong()
                },
                AtomicityProbe("fx_revaluation_line") {
                    it
                        .fetchCount(
                            FX_REVALUATION_LINE,
                            FX_REVALUATION_LINE.ORGANISATION_ID.eq(s.organisationId),
                        ).toLong()
                },
                FoundationAtomicityProbes
                    .auditEventRows(
                        s.organisationId,
                        "fx_revaluation.run",
                        "SUCCESS",
                    ).let { probe -> AtomicityProbe("audit", probe.countRows) },
                FoundationAtomicityProbes.postingRequestRows(s.organisationId),
                FoundationAtomicityProbes.journalEntryRows(s.organisationId),
                FoundationAtomicityProbes.journalLineRows(s.organisationId),
                FoundationAtomicityProbes.journalSequenceValue(s.organisationId),
            ),
        )

    private fun runsOf(s: FxRevaluationRunFixture.Scenario) =
        FX_REVALUATION_RUN.ORGANISATION_ID.eq(s.organisationId)

    /** The readiness check against the period as a close would read it. */
    private fun requireCurrent(s: FxRevaluationRunFixture.Scenario): Int =
        fixture.fx.atTenantLevel(s.tenant, s.admin) {
            postings.execute("Checking revaluation readiness") {
                closeCheck.requireCurrent(
                    FiscalPeriodSnapshot(
                        FiscalPeriodKey(s.organisationId, s.tenant.periodId),
                        s.periodEnd.withDayOfMonth(1),
                        s.periodEnd,
                        FiscalPeriodStatus.OPEN,
                    ),
                )
            }
        }

    private fun closePeriod(
        s: FxRevaluationRunFixture.Scenario,
        key: FiscalPeriodKey,
    ) {
        withRequestContext {
            lifecycle.close(FiscalPeriodStateChangeCommand(key, s.admin, reason = "Month end"))
        }
    }

    private fun statusOf(s: FxRevaluationRunFixture.Scenario): String =
        dsl
            .select(ACCOUNTING_FISCAL_PERIOD.STATUS)
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(s.tenant.periodId))
            .fetchSingle()
            .value1()
            .orEmpty()

    private fun assertDecimal(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "expected $expected, was $actual")

    private fun lineOf(
        journalEntryId: UUID,
        account: UUID,
    ) = dsl
        .selectFrom(JOURNAL_LINE)
        .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
        .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
        .fetchSingle()

    private fun entryType(journalEntryId: UUID) =
        dsl
            .select(JOURNAL_ENTRY.ENTRY_TYPE)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .fetchSingle()
            .value1()

    private fun postingDate(journalEntryId: UUID) =
        dsl
            .select(JOURNAL_ENTRY.POSTING_DATE)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .fetchSingle()
            .value1()

    private fun journalCount(
        s: FxRevaluationRunFixture.Scenario,
        type: String,
    ) = dsl.fetchCount(
        JOURNAL_ENTRY,
        JOURNAL_ENTRY.ORGANISATION_ID.eq(s.organisationId).and(JOURNAL_ENTRY.ENTRY_TYPE.eq(type)),
    )

    private fun auditRows(
        s: FxRevaluationRunFixture.Scenario,
        outcome: String,
    ) = dsl.fetchCount(
        AUDIT_EVENT,
        AUDIT_EVENT.ORGANISATION_ID
            .eq(s.organisationId)
            .and(AUDIT_EVENT.ACTION.eq("fx_revaluation.run"))
            .and(AUDIT_EVENT.OUTCOME.eq(outcome)),
    )
}
