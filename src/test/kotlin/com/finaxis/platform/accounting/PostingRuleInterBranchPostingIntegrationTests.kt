package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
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
import kotlin.test.assertNull

/**
 * Rules whose facts are in two branches, each taken through submit and approve and then posted
 * through the public port: two settlements of one account (ADR 0061 R8), and the storage bound,
 * which holds per branch journal (#519).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleInterBranchPostingIntegrationTests(
    private val rules: PostingRuleService,
    private val postingService: PostingService,
    private val postingTransactions: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture = PostingRuleFixture(dsl, rules, tenants, schema)

    @Test
    fun `a rule settling one account from two facts is approved and posts in two branches`() {
        val tenant = fixture.provisionTenant("ib-rule-settle")
        val branchB = schema.insertBranch(tenant.organisationId, "B-settle")
        val usd =
            schema.insertAccount(
                tenant.organisationId,
                "1020",
                "ASSET",
                "USD",
                isMonetary = true,
            )
        designateInterBranch(schema.insertAccount(tenant.organisationId, "1900", "ASSET"))
        realisedAccount(tenant)
        bookPositions(tenant, usd, branchB)

        // Two flagged legs on the USD account, one per fact, each collecting USD 400 at 132.
        approveRule(
            tenant,
            "COLLECTION",
            listOf(
                leg(1, PostingSide.DEBIT, tenant.cashAccountId, "KES_HERE"),
                leg(2, PostingSide.CREDIT, usd, "USD_HERE").copy(settlesAtCarrying = true),
                leg(3, PostingSide.DEBIT, tenant.cashAccountId, "KES_THERE"),
                leg(4, PostingSide.CREDIT, usd, "USD_THERE").copy(settlesAtCarrying = true),
            ),
            settlementFacts(branchB, "400.00", "132", "52800.00"),
        )
        val receipt =
            postRule(
                tenant,
                "ib-rule-collection",
                "COLLECTION",
                settlementFacts(branchB, "400.00", "132", "52800.00"),
            )

        assertEquals(2, receipt.journals.size)
        receipt.journals.forEach { journal ->
            val collected = lines(journal.journalEntryId).single { it.glAccountId == usd }
            assertEquals(0, BigDecimal("51800").compareTo(collected.functionalAmount))
            assertBalanced(journal.journalEntryId)
        }

        // Both facts in one branch are two settlement lines of one account there: still refused.
        val refused =
            assertFailsWith<InvalidOperationException> {
                postRule(
                    tenant,
                    "ib-rule-combined",
                    "COLLECTION",
                    settlementFacts(null, "100.00", "132", "13200.00"),
                )
            }
        assertEquals(PostingErrorCodes.SETTLEMENT_LINES_NOT_COMBINED, refused.code)
    }

    @Test
    fun `a transfer whose journals each fit the storage bound can also be reversed`() {
        val tenant = fixture.provisionTenant("ib-bound-reverse")
        val branchB = schema.insertBranch(tenant.organisationId, "B-bound")
        designateInterBranch(schema.insertAccount(tenant.organisationId, "1900", "ASSET"))
        approveRule(
            tenant,
            "TRANSFER",
            listOf(
                leg(1, PostingSide.DEBIT, tenant.cashAccountId, "OUT"),
                leg(2, PostingSide.CREDIT, tenant.liabilityAccountId, "IN"),
            ),
            listOf(shillings("OUT", "1.00"), shillings("IN", "1.00")),
        )
        // Each branch journal carries HUGE; the two together have one integer digit too many.
        val posted =
            postRule(
                tenant,
                "ib-bound-transfer",
                "TRANSFER",
                listOf(shillings("OUT", HUGE, branchB), shillings("IN", HUGE)),
            )

        val reversal =
            RequestContexts.with(
                RequestContext(
                    tenant = TenantContext(tenant.organisationId),
                    branch = BranchContext(tenant.branchId),
                    actor = ActorContext(tenant.checker, null, null, null),
                ),
            ) {
                withRequestContext {
                    postingService.reverse(
                        ReversePostingCommand(
                            context =
                                AccountingContext(
                                    tenant.organisationId,
                                    tenant.branchId,
                                    tenant.checker,
                                ),
                            originalJournalEntryId = posted.journalEntryId,
                            reason = "Inter-branch correction",
                            dates = PostingDateRequest(),
                        ),
                    )
                }
            }

        assertEquals(2, reversal.journals.size)
        reversal.journals.forEach { assertBalanced(it.journalEntryId) }
    }

    @Test
    fun `the storage bound is per branch journal, in a dry run and in a posting`() {
        val tenant = fixture.provisionTenant("ib-bound-forward")
        val branchB = schema.insertBranch(tenant.organisationId, "B-forward")
        designateInterBranch(schema.insertAccount(tenant.organisationId, "1900", "ASSET"))
        approveRule(
            tenant,
            "PAIRS",
            listOf(
                leg(1, PostingSide.DEBIT, tenant.cashAccountId, "OUT_HERE"),
                leg(2, PostingSide.CREDIT, tenant.liabilityAccountId, "IN_HERE"),
                leg(3, PostingSide.DEBIT, tenant.cashAccountId, "OUT_THERE"),
                leg(4, PostingSide.CREDIT, tenant.liabilityAccountId, "IN_THERE"),
            ),
            pairs(null, "1.00"),
        )
        val dryRun = { facts: List<FinancialFact> ->
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fixture.context(tenant, tenant.maker),
                        PostingIntent.Facts("SAVINGS_DEPOSIT", facts, "PAIRS"),
                        tenant.businessDate,
                        PostingRuleDryRunMode.REPORT_PROBLEM,
                    ),
                )
            }
        }

        // HUGE in the origin and HUGE in B: two journals that each fit.
        assertNull(dryRun(pairs(branchB, HUGE)).problem)
        val receipt = postRule(tenant, "ib-bound-pairs", "PAIRS", pairs(branchB, HUGE))
        assertEquals(2, receipt.journals.size)

        // Both pairs in one branch are one journal of twice HUGE, which cannot be stored.
        assertEquals(
            PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE,
            dryRun(pairs(null, HUGE)).problem?.code,
        )
        val refused =
            assertFailsWith<InvalidOperationException> {
                postRule(tenant, "ib-bound-one", "PAIRS", pairs(null, HUGE))
            }
        assertEquals(PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE, refused.code)
    }

    // ---- fixture ---------------------------------------------------------------------------

    /** USD 1000 on [usd], booked at 129.5 in the origin and again in [branchB]. */
    private fun bookPositions(
        tenant: PostingRuleFixture.Tenant,
        usd: UUID,
        branchB: UUID,
    ) {
        val facts = settlementFacts(branchB, "1000.00", "129.5", "129500.00")
        approveRule(
            tenant,
            "BOOKING",
            listOf(
                leg(1, PostingSide.DEBIT, usd, "USD_HERE"),
                leg(2, PostingSide.CREDIT, tenant.liabilityAccountId, "KES_HERE"),
                leg(3, PostingSide.DEBIT, usd, "USD_THERE"),
                leg(4, PostingSide.CREDIT, tenant.liabilityAccountId, "KES_THERE"),
            ),
            facts,
        )
        postRule(tenant, "ib-rule-booking", "BOOKING", facts)
    }

    /** A USD and a KES fact in the origin, and the same pair in [branchId]. */
    private fun settlementFacts(
        branchId: UUID?,
        usd: String,
        rate: String,
        functional: String,
    ): List<FinancialFact> =
        listOf(null to "HERE", branchId to "THERE").flatMap { (branch, place) ->
            listOf(
                FinancialFact(
                    "USD_$place",
                    MonetaryAmount(BigDecimal(usd), "USD"),
                    functionalPerUnitRate = BigDecimal(rate),
                    branchId = branch,
                ),
                FinancialFact(
                    "KES_$place",
                    MonetaryAmount(BigDecimal(functional), "KES"),
                    branchId = branch,
                ),
            )
        }

    /** Creates a rule for [productClass] and takes its version through submit and approve. */
    private fun approveRule(
        tenant: PostingRuleFixture.Tenant,
        productClass: String,
        legs: List<PostingRuleLeg>,
        previewFacts: List<FinancialFact>,
    ) {
        val ruleId = fixture.createRule(tenant, "RULE-$productClass", productClass = productClass)
        val version =
            fixture.draftVersion(tenant, tenant.businessDate, rule = ruleId, versionLegs = legs)
        fixture.submit(tenant, version, previewFacts)
        withRequestContext {
            rules.approve(fixture.transition(tenant, version.id, tenant.checker))
        }
    }

    private fun postRule(
        tenant: PostingRuleFixture.Tenant,
        reference: String,
        productClass: String,
        facts: List<FinancialFact>,
    ): PostingReceipt =
        fixture.inContext(tenant, PostingRuleFixture.MAKER) {
            postingTransactions.execute("A rule posting") {
                postingService.post(
                    PostFinancialFactsCommand(
                        context = fixture.context(tenant, PostingRuleFixture.MAKER),
                        source = AccountingSourceReference("fx", "EXCHANGE", uuidV7(), reference),
                        intent = PostingIntent.Facts("SAVINGS_DEPOSIT", facts, productClass),
                    ),
                )
            }
        }

    private fun realisedAccount(tenant: PostingRuleFixture.Tenant) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_REALISED")
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
            .where(
                GL_ACCOUNT.ID.eq(
                    schema.insertAccount(tenant.organisationId, "4990", "INCOME"),
                ),
            ).execute()
    }

    private fun shillings(
        code: String,
        amount: String,
        branchId: UUID? = null,
    ) = FinancialFact(code, MonetaryAmount(BigDecimal(amount), "KES"), branchId = branchId)

    /** A debit and credit pair of [amount] in the origin, and another in [branchId]. */
    private fun pairs(
        branchId: UUID?,
        amount: String,
    ) = listOf(
        shillings("OUT_HERE", amount),
        shillings("IN_HERE", amount),
        shillings("OUT_THERE", amount, branchId),
        shillings("IN_THERE", amount, branchId),
    )

    private fun designateInterBranch(account: UUID) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
    }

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

    private companion object {
        /** The largest order of amount that fits `NUMERIC(23, 6)` once but not twice. */
        const val HUGE = "60000000000000000.00"
    }
}
