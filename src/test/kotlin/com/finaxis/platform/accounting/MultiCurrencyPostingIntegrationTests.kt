package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.AmendManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ListManualJournalRevisionsQuery
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Posting across currencies against PostgreSQL (#122, ADR 0050): a manual journal that mixes a USD
 * account with a KES one in a KES tenant, a rule-driven posting of a USD fact, the reversal of a
 * foreign journal, a replay at the same and at a different rate, and the FX-rounding line's bound.
 *
 * The rate is the caller's declaration, stored as given; what each assertion pins is that it
 * reached `journal_line` unchanged, that the functional amounts are what balanced, and that the
 * header and the request row name the currency the ADR says they do.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class MultiCurrencyPostingIntegrationTests(
    private val manual: ManualJournalService,
    private val postingService: PostingService,
    private val rules: PostingRuleService,
    private val postingTransactions: PostingTransactionBoundary,
    private val reports: LedgerReportingService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val journals = ManualJournalFixture(dsl, manual, tenants, schema)
    private val ruleFixture = PostingRuleFixture(dsl, rules, tenants, schema)

    // ---- manual journals ------------------------------------------------------------------------

    @Test
    fun `a two-currency manual journal is approved by another person and posted at its rate`() {
        val tenant = journals.provisionTenant("fx-manual")
        val usdCash = usdAccount(tenant)

        val draft =
            createDraft(
                tenant,
                usdLine(1, usdCash, PostingSide.DEBIT, "100.00", "129.5", "12950.00"),
                kesLine(2, tenant.cashAccountId, PostingSide.CREDIT, "12950.00"),
            )
        // The draft keeps each line's declaration, and a KES line converted at par.
        val stored = storedDraftConversions(draft)
        assertEquals(
            listOf(0, 0),
            listOf(RATE, BigDecimal.ONE).zip(stored) { a, b -> a.compareTo(b.first) },
        )
        assertEquals(listOf("12950.00", "12950.00"), stored.map { it.second })
        journals.submit(tenant, ManualJournalFixture.MAKER, draft)
        val approval = approve(tenant, draft)

        assertEquals(ManualJournalStatus.POSTED, approval.journal.status)
        val header =
            dsl
                .selectFrom(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ID.eq(approval.receipt.journalEntryId))
                .fetchSingle()
        assertEquals("KES", header.currencyCode?.trim(), "a mixed journal is headed functional")
        assertEquals(0, BigDecimal("12950.00").compareTo(header.totalDebitFunctional))
        assertEquals(0, BigDecimal("12950.00").compareTo(header.totalCreditFunctional))
        val usd = postedLine(approval.receipt.journalEntryId, 1)
        assertEquals("USD", usd.currencyCode?.trim())
        assertEquals(0, BigDecimal("100.00").compareTo(usd.amount))
        assertEquals(0, RATE.compareTo(usd.exchangeRate), "the declared rate, stored as given")
        assertEquals(0, BigDecimal("12950.00").compareTo(usd.functionalAmount))
        val kes = postedLine(approval.receipt.journalEntryId, 2)
        assertEquals(0, BigDecimal.ONE.compareTo(kes.exchangeRate))

        // ADR 0050 decision 10: the journal detail shows each line's currency, amount and rate
        // beside the functional debit and credit it always showed.
        val detail =
            withRequestContext {
                reports.journalById(
                    tenant.organisationId,
                    approval.receipt.journalEntryId,
                    tenant.checker,
                )
            }
        val usdDetail = detail.lines.first()
        assertEquals("USD", usdDetail.currencyCode)
        assertEquals(0, BigDecimal("100.00").compareTo(usdDetail.amount))
        assertEquals(0, RATE.compareTo(usdDetail.exchangeRate))
        assertEquals(0, BigDecimal("12950.00").compareTo(usdDetail.debit))
        assertEquals(
            "KES",
            dsl
                .select(POSTING_REQUEST.CURRENCY_CODE)
                .from(POSTING_REQUEST)
                .where(POSTING_REQUEST.ID.eq(approval.receipt.postingRequestId))
                .fetchSingle()
                .value1()
                ?.trim(),
            "a manual journal has no facts, so its request names the functional currency",
        )
    }

    @Test
    fun `a manual line refuses another currency, a wrong conversion and a missing rate`() {
        val tenant = journals.provisionTenant("fx-manual-refusals")
        val usdCash = usdAccount(tenant)

        val wrongCurrency =
            assertFailsWith<InvalidOperationException> {
                createDraft(
                    tenant,
                    kesLine(1, usdCash, PostingSide.DEBIT, "12950.00"),
                    kesLine(2, tenant.cashAccountId, PostingSide.CREDIT, "12950.00"),
                )
            }
        assertEquals(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY, wrongCurrency.code)

        // 100.00 x 129.5 is 12950.00; a rate written the other way round (KES per USD read as
        // USD per KES) would declare 0.77 and be refused the same way.
        val mismatch =
            assertFailsWith<InvalidOperationException> {
                createDraft(
                    tenant,
                    usdLine(1, usdCash, PostingSide.DEBIT, "100.00", "129.5", "0.77"),
                    kesLine(2, tenant.cashAccountId, PostingSide.CREDIT, "0.77"),
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, mismatch.code)

        // A draft may hold a foreign line not yet converted; submission may not.
        val unconverted =
            createDraft(
                tenant,
                ManualJournalLine(1, usdCash, PostingSide.DEBIT, BigDecimal("100.00"), "USD", null),
                kesLine(2, tenant.cashAccountId, PostingSide.CREDIT, "12950.00"),
            )
        val missingRate =
            assertFailsWith<InvalidOperationException> {
                journals.submit(tenant, ManualJournalFixture.MAKER, unconverted)
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REQUIRED, missingRate.code)
        assertEquals(0, journals.journalCount(tenant), "nothing reached the ledger")
    }

    @Test
    fun `an FX-rounding line carries rounding only, never an FX difference`() {
        val tenant = journals.provisionTenant("fx-rounding")
        val usdCash = usdAccount(tenant)
        val rounding = journals.manualAccount(tenant.organisationId, "5900", "EXPENSE")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_ROUNDING")
            .where(GL_ACCOUNT.ID.eq(rounding))
            .execute()

        // Two 0.15 USD lines at 1.5 each convert to 0.225, rounded half-even to 0.22: 0.44 KES
        // against the 0.45 KES they are worth together. Unrounded, the lines balance exactly
        // against 0.45 KES (U = 0), so a 0.01 rounding line is rounding; against 0.46 KES the
        // unrounded lines miss by 0.01 (U = -0.01), which is no rounding at all.
        fun draftWithResidue(residue: String) =
            createDraft(
                tenant,
                usdLine(1, usdCash, PostingSide.DEBIT, "0.15", "1.5", "0.22"),
                usdLine(2, usdCash, PostingSide.DEBIT, "0.15", "1.5", "0.22"),
                kesLine(3, rounding, PostingSide.DEBIT, residue),
                kesLine(
                    4,
                    tenant.cashAccountId,
                    PostingSide.CREDIT,
                    (BigDecimal("0.44") + BigDecimal(residue)).toPlainString(),
                ),
            )

        val within = draftWithResidue("0.01")
        journals.submit(tenant, ManualJournalFixture.MAKER, within)
        val posted = approve(tenant, within)
        assertEquals(4, posted.receipt.lineCount)

        val beyond = draftWithResidue("0.02")
        val refused =
            assertFailsWith<InvalidOperationException> {
                journals.submit(tenant, ManualJournalFixture.MAKER, beyond)
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, refused.code)

        // ADR 0050 decision 6's counterexample in this tenant's terms: USD 1 in at 129.50 and
        // USD 1 out at 129.51 each convert exactly, and 0.01 KES to the rounding account balances
        // the journal - but that cent is the difference between two rates (U = -0.01).
        val usdOther = journals.manualAccount(tenant.organisationId, "1021", "ASSET", "USD")
        val difference =
            createDraft(
                tenant,
                usdLine(1, usdCash, PostingSide.DEBIT, "1.00", "129.50", "129.50"),
                kesLine(2, rounding, PostingSide.DEBIT, "0.01"),
                usdLine(3, usdOther, PostingSide.CREDIT, "1.00", "129.51", "129.51"),
            )
        val fxDifference =
            assertFailsWith<InvalidOperationException> {
                journals.submit(tenant, ManualJournalFixture.MAKER, difference)
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, fxDifference.code)
        assertEquals(1, journals.journalCount(tenant), "only the journal that carried rounding")
    }

    @Test
    fun `a foreign journal's reversal mirrors its amounts, its rate and its functional amounts`() {
        val tenant = journals.provisionTenant("fx-reversal")
        val usdCash = usdAccount(tenant)
        val draft =
            createDraft(
                tenant,
                usdLine(1, usdCash, PostingSide.DEBIT, "100.00", "129.5", "12950.00"),
                kesLine(2, tenant.cashAccountId, PostingSide.CREDIT, "12950.00"),
            )
        journals.submit(tenant, ManualJournalFixture.MAKER, draft)
        val original = approve(tenant, draft).receipt.journalEntryId

        // A third actor: neither the maker who drafted it nor the checker who posted it (#364).
        val reverser = journals.newAdministrator(tenant, "fx-reverser")
        val reversal =
            journals.inContext(tenant, reverser) {
                postingService.reverse(
                    ReversePostingCommand(
                        journals.context(tenant, reverser),
                        original,
                        reason = "Wrong account",
                    ),
                )
            }

        val usd = postedLine(reversal.journalEntryId, 1)
        assertEquals("CREDIT", usd.direction, "the side is mirrored")
        assertEquals("USD", usd.currencyCode?.trim())
        assertEquals(0, BigDecimal("100.00").compareTo(usd.amount))
        assertEquals(0, RATE.compareTo(usd.exchangeRate), "at the original rate, not today's")
        assertEquals(0, BigDecimal("12950.00").compareTo(usd.functionalAmount))
        assertEquals("DEBIT", postedLine(reversal.journalEntryId, 2).direction)
    }

    @Test
    fun `an amended foreign line keeps its replaced conversion in the revision`() {
        val tenant = journals.provisionTenant("fx-revision")
        val usdCash = usdAccount(tenant)
        val draft =
            journals.createLines(
                tenant,
                ManualJournalFixture.MAKER,
                listOf(
                    usdLine(1, usdCash, PostingSide.DEBIT, "100.00", "129.5", "12950.00"),
                    kesLine(2, tenant.cashAccountId, PostingSide.CREDIT, "12950.00"),
                ),
            )
        journals.inContext(tenant, ManualJournalFixture.MAKER) {
            manual.amend(
                AmendManualJournalCommand(
                    journals.context(tenant, ManualJournalFixture.MAKER),
                    draft.id,
                    draft.rowVersion,
                    journals.content(tenant, "50.00"),
                ),
            )
        }

        val replaced =
            journals
                .inContext(tenant, ManualJournalFixture.MAKER) {
                    manual.revisions(
                        ListManualJournalRevisionsQuery(
                            tenant.organisationId,
                            draft.id,
                            ManualJournalFixture.MAKER,
                        ),
                    )
                }.items
                .single()
                .lines
        // ADR 0050 decision 8: `lines_jsonb` carries `exchangeRate` and `functionalAmount`.
        assertEquals(0, RATE.compareTo(replaced.first().functionalPerUnitRate))
        assertEquals(0, BigDecimal("12950.00").compareTo(replaced.first().functionalAmount))
        assertEquals(0, BigDecimal.ONE.compareTo(replaced.last().functionalPerUnitRate))
    }

    // ---- rule-driven postings -------------------------------------------------------------------

    @Test
    fun `a USD fact posts through a USD rule, each share converted and the residual exact`() {
        val tenant = ruleFixture.provisionTenant("fx-rule")
        val usdCash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        // ADR 0050 decision 10: an income or expense account is functional, so the second credit
        // is a balance-sheet account too.
        val usdPayable = schema.insertAccount(tenant.organisationId, "2030", "LIABILITY", "USD")
        val usdSavings = schema.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD")
        val rule = ruleFixture.createRule(tenant, "SAVINGS-DEPOSIT-USD", currencyCode = "USD")
        val version =
            ruleFixture.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = rule,
                versionLegs =
                    listOf(
                        ruleLeg(1, PostingSide.DEBIT, usdCash),
                        ruleLeg(2, PostingSide.CREDIT, usdPayable, percentage = "33.333"),
                        ruleLeg(3, PostingSide.CREDIT, usdSavings, residual = true),
                    ),
            )
        ruleFixture.submit(tenant, version, listOf(usdFact("100.00", "129.5")))
        withRequestContext {
            rules.approve(ruleFixture.transition(tenant, version.id, tenant.checker))
        }

        val receipt = postFact(tenant, "fx-rule-1", "129.5")

        val header =
            dsl
                .selectFrom(
                    JOURNAL_ENTRY,
                ).where(JOURNAL_ENTRY.ID.eq(receipt.journalEntryId))
                .fetchSingle()
        assertEquals("USD", header.currencyCode?.trim(), "every leg in USD: headed in USD")
        assertEquals(0, BigDecimal("12950.00").compareTo(header.totalCreditFunctional))
        val lines = (1..3).map { postedLine(receipt.journalEntryId, it) }
        assertEquals(
            listOf("100.000000", "33.330000", "66.670000"),
            lines.map { it.amount!!.setScale(6).toPlainString() },
        )
        // 33.33 x 129.5 = 4316.235, rounded half-even to 4316.24; the residual takes the rest of
        // the side's 12950.00, though 66.67 x 129.5 alone would be 8633.765 (8633.76 half-even).
        assertEquals(
            listOf("12950.00", "4316.24", "8633.76"),
            lines.map { it.functionalAmount!!.setScale(2).toPlainString() },
        )
        assertTrue(lines.all { RATE.compareTo(it.exchangeRate) == 0 })
        val request =
            dsl
                .selectFrom(POSTING_REQUEST)
                .where(POSTING_REQUEST.ID.eq(receipt.postingRequestId))
                .fetchSingle()
        assertEquals("USD", request.currencyCode?.trim(), "the facts' currency selected the rule")
        assertEquals(version.id, request.postingRuleVersionId)
    }

    @Test
    fun `a replay at the same rate is a replay and at another rate a conflict`() {
        val tenant = ruleFixture.provisionTenant("fx-replay")
        val usdCash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val usdSavings = schema.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD")
        val rule = ruleFixture.createRule(tenant, "SAVINGS-DEPOSIT-USD", currencyCode = "USD")
        val version =
            ruleFixture.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = rule,
                versionLegs =
                    listOf(
                        ruleLeg(1, PostingSide.DEBIT, usdCash),
                        ruleLeg(2, PostingSide.CREDIT, usdSavings),
                    ),
            )
        ruleFixture.submit(tenant, version, listOf(usdFact("100.00", "129.5")))
        withRequestContext {
            rules.approve(ruleFixture.transition(tenant, version.id, tenant.checker))
        }

        val first = postFact(tenant, "fx-replay-1", "129.5")
        // The same rate at another scale is the same declaration (ADR 0050 decision 11).
        val replay = postFact(tenant, "fx-replay-1", "129.50")
        assertTrue(replay.replayed)
        assertEquals(first.journalEntryId, replay.journalEntryId)

        val conflict =
            assertFailsWith<ConflictException> { postFact(tenant, "fx-replay-1", "130") }
        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, conflict.code)
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun usdAccount(tenant: ManualJournalFixture.Tenant) =
        journals.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")

    private fun createDraft(
        tenant: ManualJournalFixture.Tenant,
        vararg lines: ManualJournalLine,
    ): UUID = journals.createLines(tenant, ManualJournalFixture.MAKER, lines.toList()).id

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

    private fun storedDraftConversions(draft: UUID): List<Pair<BigDecimal, String>> =
        dsl
            .select(MANUAL_JOURNAL_LINE.EXCHANGE_RATE, MANUAL_JOURNAL_LINE.FUNCTIONAL_AMOUNT)
            .from(MANUAL_JOURNAL_LINE)
            .where(MANUAL_JOURNAL_LINE.MANUAL_JOURNAL_ID.eq(draft))
            .orderBy(MANUAL_JOURNAL_LINE.LINE_NUMBER)
            .fetch { it.value1()!! to it.value2()!!.setScale(2).toPlainString() }

    private fun postedLine(
        journalEntryId: UUID,
        lineNumber: Int,
    ) = dsl
        .selectFrom(JOURNAL_LINE)
        .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
        .and(JOURNAL_LINE.LINE_NUMBER.eq(lineNumber))
        .fetchSingle()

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
                            SOURCE_ID,
                            reference,
                        ),
                    intent =
                        PostingIntent.Facts("SAVINGS_DEPOSIT", listOf(usdFact("100.00", rate))),
                ),
            )
        }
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
        percentage: String = "100",
        residual: Boolean = false,
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Fixed(account),
        "PRINCIPAL",
        BigDecimal(percentage),
        residual,
        null,
    )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun usdLine(
        number: Int,
        account: UUID,
        side: PostingSide,
        amount: String,
        rate: String,
        functional: String,
    ) = ManualJournalLine(
        number,
        account,
        side,
        BigDecimal(amount),
        "USD",
        null,
        functionalPerUnitRate = BigDecimal(rate),
        functionalAmount = BigDecimal(functional),
    )

    private fun kesLine(
        number: Int,
        account: UUID,
        side: PostingSide,
        amount: String,
    ) = ManualJournalLine(number, account, side, BigDecimal(amount), "KES", null)

    private companion object {
        val RATE: BigDecimal = BigDecimal("129.5")

        /** One source entity for every replay case; the idempotency key is what varies. */
        val SOURCE_ID: UUID = uuidV7()
    }
}
