package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.ExchangeRateReference
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ExchangeRateSnapshot
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceService
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRateToleranceCommand
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRatesCommand
import com.finaxis.platform.accounting.application.rates.ProposedExchangeRate
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PreviewPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The declared-rate check against PostgreSQL (#444, ADR 0054 decisions 4 to 7): a tenant enforces
 * exactly when it has an approved default tolerance, every path that carries a declared rate (a
 * manual journal at submission and at approval, a product's posting, the dry run and a rule's
 * submission) judges it by the same snapshot and function, a refusal leaves nothing behind, and a
 * tenant that enforces nothing is untouched. References and tolerances are entered through the real
 * services and their two-person rule: the maker proposes, the checker approves.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList", "TooManyFunctions")
class ExchangeRateCheckIntegrationTests(
    private val manual: ManualJournalService,
    private val postingService: PostingService,
    private val rules: PostingRuleService,
    private val rates: ExchangeRateService,
    private val tolerances: ExchangeRateToleranceService,
    private val reference: ExchangeRateReference,
    private val postingTransactions: PostingTransactionBoundary,
    private val transactionManager: PlatformTransactionManager,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val journals = ManualJournalFixture(dsl, manual, tenants, schema)
    private val ruleFixture = PostingRuleFixture(dsl, rules, tenants, schema)

    // ---- a manual journal ----------------------------------------------------------------------

    @Test
    fun `a tenant with no approved default tolerance posts any declared rate, as before`() {
        val tenant = journals.provisionTenant("rate-off")
        val usdCash = usdAccount(tenant)
        // A reference exists and a currency override is approved, and neither enforces: only a
        // default tolerance does.
        approveRate(tenant, "129.5")
        approveTolerance(tenant, currency = "USD", bps = 1)

        val draft = draft(tenant, usdCash, "1295", "129500.00")
        journals.submit(tenant, ManualJournalFixture.MAKER, draft)
        val posted = approve(tenant, draft)

        assertEquals(ManualJournalStatus.POSTED, posted.journal.status)
        val usd =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(posted.receipt.journalEntryId))
                .and(JOURNAL_LINE.CURRENCY_CODE.eq("USD"))
                .fetchSingle()
        assertEquals(0, BigDecimal("1295").compareTo(usd.exchangeRate), "stored as declared")
    }

    @Test
    fun `an enforcing tenant refuses a rate outside the band and accepts one within`() {
        val tenant = journals.provisionTenant("rate-band")
        val usdCash = usdAccount(tenant)
        approveRate(tenant, "129.5")
        approveTolerance(tenant, bps = 100)

        val typo = draft(tenant, usdCash, "1295", "129500.00")
        val refused =
            assertFailsWith<InvalidOperationException> {
                journals.submit(tenant, ManualJournalFixture.MAKER, typo)
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, refused.code)
        assertTrue("USD" in refused.safeDetail && "1295" !in refused.safeDetail)

        val inverted = draft(tenant, usdCash, "0.0077220077", "0.77")
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE,
            assertFailsWith<InvalidOperationException> {
                journals.submit(tenant, ManualJournalFixture.MAKER, inverted)
            }.code,
        )

        // 1% of 129.5 is 1.295, so 130.795 is the band edge, which is within.
        val edge = draft(tenant, usdCash, "130.795", "13079.50")
        journals.submit(tenant, ManualJournalFixture.MAKER, edge)
        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, edge).journal.status,
        )
        assertEquals(1, journals.journalCount(tenant), "only the journal within the band")
    }

    @Test
    fun `a reference superseded between submission and approval refuses the approval whole`() {
        val tenant = journals.provisionTenant("rate-superseded")
        val usdCash = usdAccount(tenant)
        approveRate(tenant, "129.5")
        approveTolerance(tenant, bps = 100)
        val draft = draft(tenant, usdCash, "129.5", "12950.00")
        journals.submit(tenant, ManualJournalFixture.MAKER, draft)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                approvalProbes(draft, tenant.organisationId),
            )
        val before = harness.snapshot()

        approveRate(tenant, "140")
        val refused = assertFailsWith<InvalidOperationException> { approve(tenant, draft) }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, refused.code)
        assertEquals(before, harness.snapshot(), "the claim, the status, the log: nothing stays")
        assertEquals(0, journals.journalCount(tenant))
        assertEquals(
            ManualJournalStatus.PENDING_APPROVAL,
            withRequestContext {
                manual.get(tenant.organisationId, draft, ManualJournalFixture.MAKER)
            }.journal.status,
        )

        approveRate(tenant, "129.5")
        approve(tenant, draft)
        val after = harness.snapshot()
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) > value },
            "every probe advanced on the one approval: $before -> $after",
        )
    }

    @Test
    fun `a reference older than the age bound is missing and one inside it is used`() {
        val strict = journals.provisionTenant("rate-age-0")
        approveRate(strict, "129.5", date = strict.businessDate.minusDays(1))
        approveTolerance(strict, bps = 100, maxAgeDays = 0)
        val missing =
            assertFailsWith<InvalidOperationException> {
                journals.submit(
                    strict,
                    ManualJournalFixture.MAKER,
                    draft(strict, usdAccount(strict), "129.5", "12950.00"),
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REFERENCE_MISSING, missing.code)

        val lenient = journals.provisionTenant("rate-age-1")
        approveRate(lenient, "129.5", date = lenient.businessDate.minusDays(1))
        approveTolerance(lenient, bps = 100, maxAgeDays = 1)
        val ok = draft(lenient, usdAccount(lenient), "129.5", "12950.00")
        journals.submit(lenient, ManualJournalFixture.MAKER, ok)
        assertEquals(ManualJournalStatus.POSTED, approve(lenient, ok).journal.status)
    }

    @Test
    fun `a currency override replaces the default band`() {
        val tenant = journals.provisionTenant("rate-override")
        val usdCash = usdAccount(tenant)
        approveRate(tenant, "129.5")
        approveTolerance(tenant, bps = 100)
        approveTolerance(tenant, currency = "USD", bps = 1000)

        // 136 is 5% above the reference: outside the default band, inside USD's own.
        val draft = draft(tenant, usdCash, "136", "13600.00")
        journals.submit(tenant, ManualJournalFixture.MAKER, draft)
        assertEquals(ManualJournalStatus.POSTED, approve(tenant, draft).journal.status)
    }

    // ---- a product's posting, the dry run and a rule's submission -----------------------------

    @Test
    fun `a product's posting is refused outside the band, leaving nothing, and posts within`() {
        val tenant = ruleFixture.provisionTenant("rate-product")
        activateUsdRule(tenant)
        enforce(tenant)

        val refused =
            assertFailsWith<InvalidOperationException> { postFact(tenant, "fx-out", "1295") }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, refused.code)
        assertEquals(0, ruleFixture.journalCount(tenant), "the claim rolled back with the refusal")
        assertEquals(
            0,
            dsl.fetchCount(
                POSTING_REQUEST,
                POSTING_REQUEST.ORGANISATION_ID.eq(tenant.organisationId),
            ),
        )

        val receipt = postFact(tenant, "fx-in", "129.5")
        assertEquals(
            1,
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(receipt.journalEntryId)),
        )
    }

    @Test
    fun `the dry run answers what the engine would, for both modes`() {
        val tenant = ruleFixture.provisionTenant("rate-dryrun")
        activateUsdRule(tenant)
        enforce(tenant)

        val strict =
            assertFailsWith<InvalidOperationException> { dryRun(tenant, "1295") }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, strict.code)
        val reported = dryRun(tenant, "1295", PostingRuleDryRunMode.REPORT_PROBLEM)
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, reported.problem?.code)
        assertNull(dryRun(tenant, "129.5", PostingRuleDryRunMode.REPORT_PROBLEM).problem)
    }

    @Test
    fun `a rule's submission preview and a version preview run the same check`() {
        val tenant = ruleFixture.provisionTenant("rate-preview")
        val usdCash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val usdSavings = schema.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD")
        val rule = ruleFixture.createRule(tenant, "SAVINGS-DEPOSIT-USD", currencyCode = "USD")
        val version = usdVersion(tenant, rule, usdCash, usdSavings)
        enforce(tenant)

        val refused =
            assertFailsWith<InvalidOperationException> {
                ruleFixture.submit(tenant, version, listOf(usdFact("100.00", "1295")))
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, refused.code)

        val previewed =
            withRequestContext {
                rules.previewVersion(
                    PreviewPostingRuleVersionCommand(
                        organisationId = tenant.organisationId,
                        actorId = tenant.maker,
                        versionId = version.id,
                        facts = listOf(usdFact("100.00", "1295")),
                        mode = PostingRuleDryRunMode.REPORT_PROBLEM,
                    ),
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, previewed.problem?.code)
        ruleFixture.submit(tenant, version, listOf(usdFact("100.00", "129.5")))
    }

    // ---- the read port -------------------------------------------------------------------------

    @Test
    fun `the read port returns the approved reference a product should declare from`() {
        val tenant = journals.provisionTenant("rate-port")
        val date = tenant.businessDate

        assertNull(reference.rateFor(tenant.organisationId, "USD", date), "nothing approved yet")
        val pending = proposeRate(tenant.organisationId, tenant.maker, "129.5", date)
        assertNull(
            reference.rateFor(tenant.organisationId, "USD", date),
            "a proposal is not a reference",
        )
        decideRate(tenant.organisationId, tenant.checker, pending)

        val found = assertNotNull(reference.rateFor(tenant.organisationId, "USD", date))
        assertEquals(date, found.rateDate)
        assertEquals(0, BigDecimal("129.5").compareTo(found.functionalPerUnitRate))
        assertEquals(
            date,
            reference.rateFor(tenant.organisationId, "USD", date.plusDays(3))?.rateDate,
            "a tenant that enforces nothing is offered the latest within the widest bound",
        )
        assertNull(reference.rateFor(tenant.organisationId, "USD", date.minusDays(1)))
        assertNull(reference.rateFor(tenant.organisationId, "EUR", date))
        assertNull(
            reference.rateFor(uuidV7(), "USD", date),
            "another tenant's rate is never visible",
        )
    }

    // ---- helpers -------------------------------------------------------------------------------

    private fun usdAccount(tenant: ManualJournalFixture.Tenant) =
        journals.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")

    /** A draft debiting [usdCash] 100.00 USD at [rate] for [functional] KES against cash. */
    private fun draft(
        tenant: ManualJournalFixture.Tenant,
        usdCash: UUID,
        rate: String,
        functional: String,
    ): UUID =
        journals
            .createLines(
                tenant,
                ManualJournalFixture.MAKER,
                listOf(
                    ManualJournalLine(
                        1,
                        usdCash,
                        PostingSide.DEBIT,
                        BigDecimal("100.00"),
                        "USD",
                        null,
                        functionalPerUnitRate = BigDecimal(rate),
                        functionalAmount = BigDecimal(functional),
                    ),
                    ManualJournalLine(
                        2,
                        tenant.cashAccountId,
                        PostingSide.CREDIT,
                        BigDecimal(functional),
                        "KES",
                        null,
                    ),
                ),
            ).id

    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        draft: UUID,
    ) = journals.inContext(tenant, tenant.checker) {
        manual.approve(
            ManualJournalTransitionCommand(
                journals.context(tenant, tenant.checker),
                draft,
                reason = "Reviewed",
            ),
        )
    }

    private fun approvalProbes(
        draftId: UUID,
        organisationId: UUID,
    ) = listOf(
        FoundationAtomicityProbes.manualJournalStatus(draftId),
        FoundationAtomicityProbes.manualJournalTransitionLogRows(organisationId),
        FoundationAtomicityProbes.postingRequestRows(organisationId),
        FoundationAtomicityProbes.journalEntryRows(organisationId),
        FoundationAtomicityProbes.journalLineRows(organisationId),
        FoundationAtomicityProbes.journalSequenceValue(organisationId),
        FoundationAtomicityProbes.auditEventRows(organisationId, "journal.approve", "SUCCESS"),
    )

    private fun approveRate(
        tenant: ManualJournalFixture.Tenant,
        value: String,
        date: LocalDate = tenant.businessDate,
    ) = approveRate(tenant.organisationId, tenant.maker, tenant.checker, value, date)

    private fun approveRate(
        organisationId: UUID,
        proposer: UUID,
        approver: UUID,
        value: String,
        date: LocalDate,
    ) = decideRate(organisationId, approver, proposeRate(organisationId, proposer, value, date))

    private fun proposeRate(
        organisationId: UUID,
        proposer: UUID,
        value: String,
        date: LocalDate,
    ) = withRequestContext {
        rates.propose(
            ProposeExchangeRatesCommand(
                organisationId,
                proposer,
                listOf(
                    ProposedExchangeRate("USD", ExchangeRateType.DAILY, date, value.toBigDecimal()),
                ),
            ),
        )
    }.single()

    private fun decideRate(
        organisationId: UUID,
        approver: UUID,
        pending: ExchangeRateSnapshot,
    ) = withRequestContext {
        rates.approve(ExchangeRateDecisionCommand(organisationId, pending.id, approver))
    }

    private fun approveTolerance(
        tenant: ManualJournalFixture.Tenant,
        currency: String? = null,
        bps: Int,
        maxAgeDays: Int = 0,
    ) = approveTolerance(
        tenant.organisationId,
        tenant.maker,
        tenant.checker,
        currency,
        bps,
        maxAgeDays,
    )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun approveTolerance(
        organisationId: UUID,
        proposer: UUID,
        approver: UUID,
        currency: String? = null,
        bps: Int,
        maxAgeDays: Int = 0,
    ) {
        val pending =
            withRequestContext {
                tolerances.propose(
                    ProposeExchangeRateToleranceCommand(
                        organisationId,
                        proposer,
                        currency,
                        bps,
                        maxAgeDays,
                    ),
                )
            }
        withRequestContext {
            tolerances.approve(
                ExchangeRateToleranceDecisionCommand(organisationId, pending.id, approver),
            )
        }
    }

    /** Approves a USD reference of 129.5 for the business date and a default band of 1%. */
    private fun enforce(tenant: PostingRuleFixture.Tenant) {
        val (org, maker, checker) = Triple(tenant.organisationId, tenant.maker, tenant.checker)
        approveRate(org, maker, checker, "129.5", tenant.businessDate)
        approveTolerance(org, maker, checker, bps = 100)
    }

    /** A USD rule and its version, approved, so a USD fact posts and dry-runs through it. */
    private fun activateUsdRule(tenant: PostingRuleFixture.Tenant) {
        val usdCash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val usdSavings = schema.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD")
        val rule = ruleFixture.createRule(tenant, "SAVINGS-DEPOSIT-USD", currencyCode = "USD")
        val version = usdVersion(tenant, rule, usdCash, usdSavings)
        ruleFixture.submit(tenant, version, listOf(usdFact("100.00", "129.5")))
        withRequestContext {
            rules.approve(ruleFixture.transition(tenant, version.id, tenant.checker))
        }
    }

    private fun usdVersion(
        tenant: PostingRuleFixture.Tenant,
        rule: UUID,
        debit: UUID,
        credit: UUID,
    ) = ruleFixture.draftVersion(
        tenant,
        from = tenant.businessDate,
        rule = rule,
        versionLegs =
            listOf(ruleLeg(1, PostingSide.DEBIT, debit), ruleLeg(2, PostingSide.CREDIT, credit)),
    )

    private fun postFact(
        tenant: PostingRuleFixture.Tenant,
        reference: String,
        rate: String,
    ) = ruleFixture.inContext(tenant, PostingRuleFixture.MAKER) {
        postingTransactions.execute("A USD savings deposit") {
            postingService.post(
                PostFinancialFactsCommand(
                    context = ruleFixture.context(tenant, PostingRuleFixture.MAKER),
                    source =
                        AccountingSourceReference(
                            "savings",
                            "SAVINGS_DEPOSIT",
                            uuidV7(),
                            reference,
                        ),
                    intent =
                        PostingIntent.Facts("SAVINGS_DEPOSIT", listOf(usdFact("100.00", rate))),
                ),
            )
        }
    }

    private fun dryRun(
        tenant: PostingRuleFixture.Tenant,
        rate: String,
        mode: PostingRuleDryRunMode = PostingRuleDryRunMode.STRICT,
    ) = withRequestContext {
        rules.dryRun(
            PostingRuleDryRunCommand(
                ruleFixture.context(tenant, tenant.maker),
                PostingIntent.Facts("SAVINGS_DEPOSIT", listOf(usdFact("100.00", rate))),
                tenant.businessDate,
                mode,
            ),
        )
    }

    private fun usdFact(
        amount: String,
        rate: String,
    ) = FinancialFact(
        "PRINCIPAL",
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
    )

    private fun ruleLeg(
        number: Int,
        side: PostingSide,
        account: UUID,
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Fixed(account),
        "PRINCIPAL",
        BigDecimal("100"),
        false,
        null,
    )
}
