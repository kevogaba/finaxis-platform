package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The posting-rule window proof (#365) over a posting across branches (#519): a request that wrote
 * one journal per branch is one finding, not one per journal (the store's per-request key, M4).
 *
 * The planted defect is a version the posting's date falls outside of, written as the owner, since
 * the application role may not rewrite a request's rule version (`V42`). The owner connection is
 * the fixture's, as CLAUDE.md allows for setting up what the application may not do.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterBranchWindowProofIntegrationTests(
    rules: PostingRuleService,
    organisationProvisioningService: OrganisationProvisioningService,
    private val engine: PostingEngine,
    private val postingTransactions: PostingTransactionBoundary,
    private val integrity: JournalIntegrityStore,
    database: SharedTestContainers.IsolatedPostgresDatabase,
) {
    private val owner = database.ownerDsl
    private val schema = JournalSchemaFixture(owner)
    private val fx =
        PostingRuleFixture(
            owner,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, owner),
            schema,
        )

    @Test
    fun `a cross-branch posting outside its version's window is one finding, not per journal`() {
        val tenant = fx.provisionTenant("window-proof-cross-branch")
        val today = tenant.businessDate
        val receipt = postAcrossBranches(tenant, "window-cross-${uuidV7()}")
        assertEquals(2, receipt.journals.size, "one journal per branch")
        assertEquals(
            emptyList(),
            integrity.postingRuleWindowViolations(
                tenant.organisationId,
                today.minusDays(100),
                today.plusDays(20),
                limit = 1000,
            ),
            "the control: a posting that cites no version is no finding",
        )

        // A draft the posting's date falls outside of, cited as a version changed outside the
        // service would have it.
        val draft = fx.draftVersion(tenant, from = today.plusDays(10))
        owner
            .update(POSTING_REQUEST)
            .set(POSTING_REQUEST.POSTING_RULE_VERSION_ID, draft.id)
            .where(POSTING_REQUEST.ID.eq(receipt.postingRequestId))
            .execute()

        val findings =
            integrity.postingRuleWindowViolations(
                tenant.organisationId,
                today.minusDays(100),
                today.plusDays(20),
                limit = 1000,
            )
        assertEquals(1, findings.size, "one request, however many journals it wrote")
        assertEquals(receipt.postingRequestId, findings.single().postingRequestId)
    }

    /** One posting with a fact in the origin and one in a counterpart branch, balanced. */
    private fun postAcrossBranches(
        tenant: PostingRuleFixture.Tenant,
        reference: String,
    ): PostingReceipt {
        val branchB = schema.insertBranch(tenant.organisationId, "B-window")
        val inter = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
        owner
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(inter))
            .execute()
        val context =
            AccountingContext(tenant.organisationId, tenant.branchId, PostingRuleFixture.MAKER)
        val source = AccountingSourceReference("savings", "SAVINGS_DEPOSIT", uuidV7(), reference)
        val amount = MonetaryAmount(AMOUNT, KES)
        return fx.inContext(tenant, PostingRuleFixture.MAKER) {
            postingTransactions.execute("A cross-branch posting") {
                engine.post(
                    LedgerPostingRequest(
                        context = context,
                        source = source,
                        eventCode = "SAVINGS_DEPOSIT",
                        entryType = JournalEntryType.STANDARD,
                        narrative = "Cross-branch window",
                        dates = PostingDateRequest(),
                        financialFacts =
                            listOf(
                                FinancialFact("AMOUNT", amount),
                                FinancialFact("AMOUNT", amount, branchId = branchB),
                            ),
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(tenant.liabilityAccountId, PostingSide.CREDIT, amount),
                            PostingLeg(
                                tenant.cashAccountId,
                                PostingSide.DEBIT,
                                amount,
                                branchId = branchB,
                            ),
                        ),
                        null,
                    )
                }
            }
        }
    }

    private companion object {
        val AMOUNT: BigDecimal = BigDecimal("500.00")
        const val KES = "KES"
    }
}
