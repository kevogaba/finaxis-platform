package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PreviewPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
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
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A posting-rule version whose facts are in two branches, through the public posting port and the
 * rule service on PostgreSQL (#519, ADR 0061 D3, R2, M5, M9).
 *
 * The version is an exchange: USD given (debited), EUR received (credited), and its declared
 * rounding leg. The branch of a fact is the only thing that varies between the tests, so each
 * one asks the production path where its legs land.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleInterBranchIntegrationTests(
    private val rules: PostingRuleService,
    private val postingService: PostingService,
    private val postingTransactions: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture = PostingRuleFixture(dsl, rules, tenants, schema)

    /** An exchange version in [tenant], its USD fact to be placed in [branchB]. */
    private class Exchange(
        val tenant: PostingRuleFixture.Tenant,
        val versionId: UUID,
        val usdCash: UUID,
        val eurCash: UUID,
        val rounding: UUID,
        val branchB: UUID,
    )

    @Test
    fun `a rule posting whose USD fact is in another branch splits into two journals`() {
        val x = exchange("ib-rule-split", interBranch = true)

        val receipt = post(x, "ib-rule-split", crossFacts(x))

        assertEquals(2, receipt.journals.size, "the origin and the USD fact's branch")
        val origin = receipt.journals.single { it.branchId == x.tenant.branchId }.journalEntryId
        val branch = receipt.journals.single { it.branchId == x.branchB }.journalEntryId

        // The rounding residue is the origin's own leg: in the origin's journal and nowhere else
        // (ADR 0057 decision 4, ADR 0061 D3).
        val rounding = lines(origin).single { it.glAccountId == x.rounding }
        assertEquals("CREDIT", rounding.direction)
        assertEquals(0, BigDecimal("0.01").compareTo(rounding.functionalAmount))
        assertEquals(0L, count(branch, x.rounding), "no rounding line in the branch")

        // USD 100.01 at 129.53 is 12954.30 in the branch, and the branch's own balancing line
        // books that difference to the INTER_BRANCH account.
        val usd = lines(branch).single { it.glAccountId == x.usdCash }
        assertEquals("DEBIT", usd.direction)
        assertEquals(0, BigDecimal("12954.30").compareTo(usd.functionalAmount))
        val balancing = lines(branch).single { it.glAccountId == interBranchAccount(x.tenant) }
        assertEquals("CREDIT", balancing.direction)
        assertEquals(0, BigDecimal("12954.30").compareTo(balancing.functionalAmount))
        assertEquals(0, BigDecimal.ZERO.compareTo(netInterBranch(x.tenant)), "nets to zero")
        assertBalanced(origin)
        assertBalanced(branch)
    }

    @Test
    fun `a rule posting with every fact in another branch is refused, rounding leg or not`() {
        val x = exchange("ib-rule-no-origin", interBranch = true)
        // Both facts in B: the origin's only leg would be the rounding residue of 0.01 (M9).
        val allInB =
            listOf(
                FinancialFact(
                    "GIVEN",
                    MonetaryAmount(BigDecimal("100.01"), "USD"),
                    functionalPerUnitRate = BigDecimal("129.53"),
                    branchId = x.branchB,
                ),
                FinancialFact(
                    "RECEIVED",
                    MonetaryAmount(BigDecimal("100.00"), "EUR"),
                    functionalPerUnitRate = BigDecimal("129.542948"),
                    branchId = x.branchB,
                ),
            )
        val before = requestCount(x.tenant)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                post(x, "ib-rule-no-origin", allInB)
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED, refusal.code)
        assertEquals(before, requestCount(x.tenant), "no claim was written")
        assertEquals(0, fixture.journalCount(x.tenant), "no journal was written")
    }

    @Test
    fun `a dry run from the head office refuses a cross-branch rule posting`() {
        val x = exchange("ib-dry-head-office", interBranch = true)
        val headOffice = AccountingContext(x.tenant.organisationId, null, x.tenant.maker)

        val lenient =
            withRequestContext {
                rules.dryRun(dryRunCommand(x, headOffice, PostingRuleDryRunMode.REPORT_PROBLEM))
            }
        assertEquals(PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED, lenient.problem?.code)

        val strict =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    rules.dryRun(dryRunCommand(x, headOffice, PostingRuleDryRunMode.STRICT))
                }
            }
        assertEquals(PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED, strict.code)
    }

    @Test
    fun `a dry run and a preview report a missing inter-branch account, as a posting does`() {
        val x = exchange("ib-no-account", interBranch = false)
        val origin = fixture.context(x.tenant, x.tenant.maker)

        val dry =
            withRequestContext {
                rules.dryRun(dryRunCommand(x, origin, PostingRuleDryRunMode.REPORT_PROBLEM))
            }
        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING, dry.problem?.code)

        val preview =
            withRequestContext {
                rules.previewVersion(
                    PreviewPostingRuleVersionCommand(
                        organisationId = x.tenant.organisationId,
                        actorId = x.tenant.maker,
                        versionId = x.versionId,
                        facts = crossFacts(x),
                        mode = PostingRuleDryRunMode.REPORT_PROBLEM,
                    ),
                )
            }
        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING, preview.problem?.code)
    }

    @Test
    fun `a dry run reports an origin with no leg of its own, not counting the rounding leg`() {
        val x = exchange("ib-dry-no-origin", interBranch = true)
        val allInB =
            listOf(
                FinancialFact(
                    "GIVEN",
                    MonetaryAmount(BigDecimal("100.01"), "USD"),
                    functionalPerUnitRate = BigDecimal("129.53"),
                    branchId = x.branchB,
                ),
                FinancialFact(
                    "RECEIVED",
                    MonetaryAmount(BigDecimal("100.00"), "EUR"),
                    functionalPerUnitRate = BigDecimal("129.542948"),
                    branchId = x.branchB,
                ),
            )
        val intent = PostingIntent.Facts("SAVINGS_DEPOSIT", allInB, PRODUCT_CLASS)

        val dry =
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fixture.context(x.tenant, x.tenant.maker),
                        intent,
                        x.tenant.businessDate,
                        PostingRuleDryRunMode.REPORT_PROBLEM,
                    ),
                )
            }
        assertEquals(PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED, dry.problem?.code)
    }

    @Test
    fun `a dry run names an explicit origin as the origin, not as its id`() {
        val x = exchange("ib-dry-explicit", interBranch = true)
        val facts =
            listOf(
                FinancialFact(
                    "GIVEN",
                    MonetaryAmount(BigDecimal("100.01"), "USD"),
                    functionalPerUnitRate = BigDecimal("129.53"),
                    branchId = x.tenant.branchId,
                ),
                FinancialFact(
                    "RECEIVED",
                    MonetaryAmount(BigDecimal("100.00"), "EUR"),
                    functionalPerUnitRate = BigDecimal("129.542948"),
                    branchId = x.branchB,
                ),
            )
        val intent = PostingIntent.Facts("SAVINGS_DEPOSIT", facts, PRODUCT_CLASS)

        val dry =
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fixture.context(x.tenant, x.tenant.maker),
                        intent,
                        x.tenant.businessDate,
                        PostingRuleDryRunMode.REPORT_PROBLEM,
                    ),
                )
            }

        assertNull(dry.problem)
        assertTrue(dry.legs.any { it.branchId == null }, "the origin leg reports null")
        assertTrue(dry.legs.none { it.branchId == x.tenant.branchId }, "never the origin's id")
        assertTrue(dry.legs.any { it.branchId == x.branchB }, "the branch's leg names it")
    }

    @Test
    fun `a preview naming every branch, the origin included, reports no origin problem`() {
        val x = exchange("ib-preview-explicit", interBranch = true)
        // The dry run and a posting from the origin take these facts: a preview names no origin,
        // so it cannot know that one of the two branches is not it.
        val facts =
            listOf(
                crossFacts(x)[0],
                crossFacts(x)[1].copy(branchId = x.tenant.branchId),
            )

        listOf(PostingRuleDryRunMode.REPORT_PROBLEM, PostingRuleDryRunMode.STRICT)
            .forEach { mode ->
                val preview =
                    withRequestContext {
                        rules.previewVersion(
                            PreviewPostingRuleVersionCommand(
                                organisationId = x.tenant.organisationId,
                                actorId = x.tenant.maker,
                                versionId = x.versionId,
                                facts = facts,
                                mode = mode,
                            ),
                        )
                    }
                assertNull(preview.problem, "$mode")
            }
        assertEquals(2, post(x, "ib-preview-explicit", facts).journals.size)
    }

    // ---- fixture -------------------------------------------------------------------------------

    private fun dryRunCommand(
        x: Exchange,
        context: AccountingContext,
        mode: PostingRuleDryRunMode,
    ) = PostingRuleDryRunCommand(
        context,
        PostingIntent.Facts("SAVINGS_DEPOSIT", crossFacts(x), PRODUCT_CLASS),
        x.tenant.businessDate,
        mode,
    )

    /** The USD fact in the branch B and the EUR fact in the origin, as the exchange is posted. */
    private fun crossFacts(x: Exchange): List<FinancialFact> =
        listOf(
            FinancialFact(
                "GIVEN",
                MonetaryAmount(BigDecimal("100.01"), "USD"),
                functionalPerUnitRate = BigDecimal("129.53"),
                branchId = x.branchB,
            ),
            FinancialFact(
                "RECEIVED",
                MonetaryAmount(BigDecimal("100.00"), "EUR"),
                functionalPerUnitRate = BigDecimal("129.542948"),
            ),
        )

    /** Posts [facts] of the approved exchange through the public port, from the tenant's origin. */
    private fun post(
        x: Exchange,
        reference: String,
        facts: List<FinancialFact>,
    ): PostingReceipt =
        fixture.inContext(x.tenant, PostingRuleFixture.MAKER) {
            postingTransactions.execute("An exchange across branches") {
                postingService.post(
                    PostFinancialFactsCommand(
                        context = fixture.context(x.tenant, PostingRuleFixture.MAKER),
                        source = AccountingSourceReference("fx", "EXCHANGE", uuidV7(), reference),
                        intent = PostingIntent.Facts("SAVINGS_DEPOSIT", facts, PRODUCT_CLASS),
                    ),
                )
            }
        }

    /**
     * Creates the exchange rule, optionally the tenant's INTER_BRANCH account, and approves its
     * version through the maker and checker, previewed against [crossFacts].
     */
    private fun exchange(
        label: String,
        interBranch: Boolean,
    ): Exchange {
        val tenant = fixture.provisionTenant(label)
        val branchB = schema.insertBranch(tenant.organisationId, "B-$label")
        val usdCash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val eurCash = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "EUR")
        val rounding =
            dsl
                .insertInto(GL_ACCOUNT)
                .set(GL_ACCOUNT.IS_MONETARY, false)
                .set(GL_ACCOUNT.ORGANISATION_ID, tenant.organisationId)
                .set(GL_ACCOUNT.ACCOUNT_CODE, "5090")
                .set(GL_ACCOUNT.ACCOUNT_NAME, "FX rounding")
                .set(GL_ACCOUNT.ACCOUNT_CLASS, "EXPENSE")
                .set(GL_ACCOUNT.ACCOUNT_USAGE, "POSTABLE")
                .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, true)
                .set(GL_ACCOUNT.CURRENCY_CODE, "KES")
                .set(GL_ACCOUNT.DESIGNATION, "FX_ROUNDING")
                .set(GL_ACCOUNT.STATUS, "ACTIVE")
                .set(GL_ACCOUNT.CREATED_AT, OffsetDateTime.now())
                .set(GL_ACCOUNT.UPDATED_AT, OffsetDateTime.now())
                .returning(GL_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        if (interBranch) {
            designateInterBranch(schema.insertAccount(tenant.organisationId, "1900", "ASSET"))
        }
        val ruleId = fixture.createRule(tenant, "FX-EXCHANGE-$label", productClass = PRODUCT_CLASS)
        val legs =
            listOf(
                leg(1, PostingSide.DEBIT, usdCash, "GIVEN"),
                leg(2, PostingSide.CREDIT, eurCash, "RECEIVED"),
                PostingRuleLeg(
                    3,
                    null,
                    LegAccount.Fixed(rounding),
                    null,
                    BigDecimal("100"),
                    isResidual = false,
                    narrative = null,
                    isRounding = true,
                ),
            )
        val version =
            fixture.draftVersion(
                tenant,
                tenant.businessDate,
                rule = ruleId,
                versionLegs = legs,
            )
        val x = Exchange(tenant, version.id, usdCash, eurCash, rounding, branchB)
        fixture.submit(tenant, version, crossFacts(x))
        withRequestContext {
            rules.approve(fixture.transition(tenant, version.id, tenant.checker))
        }
        return x
    }

    private fun designateInterBranch(account: UUID) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
    }

    private fun interBranchAccount(tenant: PostingRuleFixture.Tenant): UUID =
        dsl
            .select(GL_ACCOUNT.ID)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(GL_ACCOUNT.DESIGNATION.eq("INTER_BRANCH"))
            .fetchSingle()
            .value1()!!

    private fun leg(
        number: Int,
        side: PostingSide,
        account: UUID,
        source: String,
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Fixed(account),
        source,
        BigDecimal("100"),
        false,
        null,
    )

    private fun lines(journalEntryId: UUID) =
        dsl
            .selectFrom(JOURNAL_LINE)
            .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
            .fetch()

    private fun count(
        journalEntryId: UUID,
        account: UUID,
    ): Long =
        dsl
            .fetchCount(
                JOURNAL_LINE,
                JOURNAL_LINE.JOURNAL_ENTRY_ID
                    .eq(journalEntryId)
                    .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account)),
            ).toLong()

    /** The lines of a journal balance: debits less credits is zero. */
    private fun assertBalanced(journalEntryId: UUID) {
        val net =
            lines(journalEntryId).fold(BigDecimal.ZERO) { total, line ->
                if (line.direction == PostingSide.DEBIT.name) {
                    total + requireNotNull(line.functionalAmount)
                } else {
                    total - requireNotNull(line.functionalAmount)
                }
            }
        assertEquals(0, net.signum(), "the lines of a journal balance")
    }

    private fun requestCount(tenant: PostingRuleFixture.Tenant): Int =
        dsl.fetchCount(POSTING_REQUEST, POSTING_REQUEST.ORGANISATION_ID.eq(tenant.organisationId))

    /** The functional net of the tenant's INTER_BRANCH lines: debits less credits. */
    private fun netInterBranch(tenant: PostingRuleFixture.Tenant): BigDecimal =
        dsl
            .select(JOURNAL_LINE.DIRECTION, JOURNAL_LINE.FUNCTIONAL_AMOUNT)
            .from(JOURNAL_LINE)
            .join(GL_ACCOUNT)
            .on(GL_ACCOUNT.ID.eq(JOURNAL_LINE.GL_ACCOUNT_ID))
            .where(GL_ACCOUNT.DESIGNATION.eq("INTER_BRANCH"))
            .and(GL_ACCOUNT.ORGANISATION_ID.eq(tenant.organisationId))
            .fetch()
            .fold(BigDecimal.ZERO) { total, line ->
                val amount = line.value2() ?: BigDecimal.ZERO
                if (line.value1().toString() == PostingSide.DEBIT.name) {
                    total + amount
                } else {
                    total - amount
                }
            }

    private companion object {
        const val PRODUCT_CLASS = "EXCHANGE"
    }
}
