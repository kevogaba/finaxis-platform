package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.BreakGlassGrantFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * One posting that spans branches (#519, ADR 0061 D3) through the production engine: one balanced
 * journal per branch, linked through the tenant's INTER_BRANCH account, numbered in one gapless
 * sequence, and refused before any claim when the origin is not part of it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterBranchPostingIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
    private val engine: PostingEngine,
    private val postingTransactions: PostingTransactionBoundary,
    private val transactionManager: PlatformTransactionManager,
    private val cacheInvalidator: PermissionCacheInvalidator,
) {
    private val posting =
        PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)
    private val member =
        PostingTenantFixture(
            dsl,
            organisationProvisioningService,
            engine,
            ACTOR,
            administrator = false,
        )
    private val schema = JournalSchemaFixture(dsl)
    private val grants = BreakGlassGrantFixture(dsl)

    @Test
    fun `a cross-branch posting writes a journal per branch, and a replay reuses the claim`() {
        val tenant = posting.provisionTenant("inter-branch-two")
        val branchB = schema.insertBranch(tenant.organisationId, "B-2")
        interBranchAccount(tenant)

        val first = inTransaction(tenant) { postAcross(tenant, "ib-1", branchB) }

        assertEquals(2, first.journals.size)
        assertEquals(
            tenant.branchId,
            first.journals.first().branchId,
            "the origin journal comes first",
        )
        assertEquals(branchB, first.journals.last().branchId)
        assertEquals(
            first.journals.first().entryNumber + 1,
            first.journals.last().entryNumber,
            "the two journals take consecutive numbers",
        )
        assertEquals(
            0,
            netInterBranch(tenant).compareTo(BigDecimal.ZERO),
            "the inter-branch account nets to zero across the request",
        )

        val replay = inTransaction(tenant) { postAcross(tenant, "ib-1", branchB) }

        assertTrue(replay.replayed)
        assertEquals(first.journals, replay.journals, "a retry gets the same journals back")
        assertEquals(2, journalCount(tenant), "a retry writes no journal of its own")
    }

    @Test
    fun `a cross-branch request whose origin has no leg is refused and its claim rolled back`() {
        val tenant = posting.provisionTenant("inter-branch-no-origin")
        val branchB = schema.insertBranch(tenant.organisationId, "B-3")
        interBranchAccount(tenant)
        val before = posting.inContext(tenant) { requestCount(tenant) }

        val error =
            assertFailsWith<InvalidOperationException> {
                posting.inContext(tenant) {
                    postingTransactions.execute("origin-less") {
                        // Both legs sit on branch B and the facts name it: the origin has no leg.
                        engine.post(request(tenant, "ib-no-origin", branchB, branchB)) {
                            ResolvedLegs(legs(tenant, branchB, originLeg = branchB), null)
                        }
                    }
                }
            }

        // The refusal is found after the claim (R2 needs the resolved legs), so the claim is
        // written
        // and then rolled back with the transaction: the request count is unchanged afterwards.
        assertEquals(PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED, error.code)
        assertEquals(
            before,
            posting.inContext(tenant) { requestCount(tenant) },
            "the claim was rolled back with the refused transaction",
        )
    }

    @Test
    fun `a retry of a cross-branch reference naming another branch conflicts and writes nothing`() {
        val tenant = posting.provisionTenant("inter-branch-other-counterpart")
        val branchB = schema.insertBranch(tenant.organisationId, "B-9")
        val branchC = schema.insertBranch(tenant.organisationId, "C-9")
        interBranchAccount(tenant)
        inTransaction(tenant) { postAcross(tenant, "ib-counterpart", branchB) }
        val journalsBefore = journalCount(tenant)

        // The same source reference names branch C where the committed request named B. The
        // branch is in the digest, so the retry is a different request, not a replay of the first.
        val conflict =
            assertFailsWith<ConflictException> {
                inTransaction(tenant) { postAcross(tenant, "ib-counterpart", branchC) }
            }

        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, conflict.code)
        assertEquals(journalsBefore, journalCount(tenant), "no journal was written")
    }

    @Test
    fun `a cross-branch request without an inter-branch account writes nothing`() {
        val tenant = posting.provisionTenant("inter-branch-no-account")
        val branchB = schema.insertBranch(tenant.organisationId, "B-4")

        val error =
            assertFailsWith<ConflictException> {
                posting.inContext(tenant) {
                    postingTransactions.execute("no-account") {
                        engine.post(request(tenant, "ib-no-account", branchB)) {
                            ResolvedLegs(legs(tenant, branchB), null)
                        }
                    }
                }
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING, error.code)
        assertEquals(0, posting.inContext(tenant) { requestCount(tenant) })
    }

    @Test
    fun `a member without journal post inter-branch is refused with 403 and writes no claim`() {
        val tenant = member.provisionTenant("inter-branch-no-permission")
        val branchB = schema.insertBranch(tenant.organisationId, "B-5")
        interBranchAccount(tenant)

        val error =
            assertFailsWith<MissingPermissionException> {
                posting.inContext(tenant) {
                    postingTransactions.execute("no-permission") {
                        postAcross(tenant, "ib-denied", branchB)
                    }
                }
            }

        assertEquals("journal.post_inter_branch", error.permissionCode)
        assertEquals(
            0,
            posting.inContext(tenant) { requestCount(tenant) },
            "the claim is never written",
        )
    }

    @Test
    fun `revoking journal post inter-branch stops a new reference, not a committed replay`() {
        val tenant = member.provisionTenant("inter-branch-revoked")
        val branchB = schema.insertBranch(tenant.organisationId, "B-6")
        interBranchAccount(tenant)
        val assignment =
            grants.grantBreakGlass(
                tenant.organisationId,
                ACTOR,
                "journal.post_inter_branch",
            )
        val committed =
            posting.inContext(tenant) {
                postingTransactions.execute("granted") { postAcross(tenant, "ib-r1", branchB) }
            }

        grants.revoke(assignment)
        cacheInvalidator.evictMembership(grants.membershipId(tenant.organisationId, ACTOR))

        val replay =
            posting.inContext(tenant) {
                postingTransactions.execute("retry") { postAcross(tenant, "ib-r1", branchB) }
            }
        assertEquals(
            committed.journals,
            replay.journals,
            "a committed request replays without a permission check",
        )

        assertFailsWith<MissingPermissionException> {
            posting.inContext(tenant) {
                postingTransactions.execute("fresh") { postAcross(tenant, "ib-r2", branchB) }
            }
        }
    }

    @Test
    fun `a cross-branch posting that fails after both journals were written leaves nothing`() {
        val tenant = posting.provisionTenant("inter-branch-rollback")
        val branchB = schema.insertBranch(tenant.organisationId, "B-7")
        interBranchAccount(tenant)
        val harness = harness(tenant)

        harness.assertRollsBackAtomically(IllegalStateException::class) {
            posting.inContext(tenant) {
                postingTransactions.execute("failing") {
                    postAcross(tenant, "ib-rollback", branchB)
                    error("simulated failure after both branch journals were written")
                }
            }
        }
    }

    @Test
    fun `a duplicate cross-branch request applies once across its requests, journals and lines`() {
        val tenant = posting.provisionTenant("inter-branch-duplicate")
        val branchB = schema.insertBranch(tenant.organisationId, "B-8")
        interBranchAccount(tenant)

        harness(tenant).assertDuplicateAppliesOnce(
            mapOf(
                "posting_request" to 1L,
                "journal_entry" to 2L,
                "journal_line" to 4L,
                "reference_sequence[JOURNAL]" to 2L,
            ),
        ) {
            posting.inContext(tenant) {
                postingTransactions.execute("duplicate") { postAcross(tenant, "ib-dup", branchB) }
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** The tenant's INTER_BRANCH account: an ordinary asset, designated by the owner's SQL. */
    private fun interBranchAccount(tenant: Tenant): UUID {
        val id = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(id))
            .execute()
        return id
    }

    /** Origin credits 500 to the liability; branch [counterpart] debits 500 to the asset. */
    private fun postAcross(
        tenant: Tenant,
        reference: String,
        counterpart: UUID,
    ): PostingReceipt =
        engine.post(request(tenant, reference, counterpart)) {
            ResolvedLegs(legs(tenant, counterpart), null)
        }

    private fun request(
        tenant: Tenant,
        reference: String,
        counterpart: UUID,
        factBranch: UUID = counterpart,
    ) = LedgerPostingRequest(
        context = posting.context(tenant),
        source = posting.source(reference),
        eventCode = "SAVINGS_DEPOSIT",
        entryType = JournalEntryType.STANDARD,
        narrative = "Cross-branch deposit",
        dates = PostingDateRequest(),
        financialFacts =
            listOf(
                FinancialFact("AMOUNT", MonetaryAmount(AMOUNT, KES)),
                FinancialFact("AMOUNT", MonetaryAmount(AMOUNT, KES), branchId = factBranch),
            ),
    )

    /** Runs [block] as one posting transaction in the tenant's context, as callers do. */
    private fun <T : Any> inTransaction(
        tenant: Tenant,
        block: () -> T,
    ): T = posting.inContext(tenant) { postingTransactions.execute("inter-branch") { block() } }

    /** The origin credits 500; [counterpart] debits 500; [originLeg] names the credit's branch. */
    private fun legs(
        tenant: Tenant,
        counterpart: UUID,
        originLeg: UUID? = null,
    ) = listOf(
        PostingLeg(
            tenant.creditAccountId,
            PostingSide.CREDIT,
            MonetaryAmount(AMOUNT, KES),
            subledgerReference = "SAV-0001",
            branchId = originLeg,
        ),
        PostingLeg(
            tenant.debitAccountId,
            PostingSide.DEBIT,
            MonetaryAmount(AMOUNT, KES),
            branchId = counterpart,
        ),
    )

    /** The functional net of the tenant's INTER_BRANCH lines: debits less credits. */
    private fun netInterBranch(tenant: Tenant): BigDecimal =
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

    private fun requestCount(tenant: Tenant): Int =
        dsl.fetchCount(POSTING_REQUEST, POSTING_REQUEST.ORGANISATION_ID.eq(tenant.organisationId))

    private fun journalCount(tenant: Tenant): Int =
        dsl.fetchCount(
            JOURNAL_ENTRY,
            JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId),
        )

    private fun harness(tenant: Tenant) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val AMOUNT: BigDecimal = BigDecimal("500.00")
        const val KES = "KES"
    }
}
