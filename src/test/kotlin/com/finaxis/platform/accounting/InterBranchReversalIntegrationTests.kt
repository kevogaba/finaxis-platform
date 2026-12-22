package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.BreakGlassGrantFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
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
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A reversal of a posting that spans branches (#519, Task 5, ADR 0061 B2 and D3) through the
 * production services on PostgreSQL: the named journal's whole group reverses or none of it, each
 * reversal journal mirrors its original's lines exactly, and the group is reached from any of its
 * journals.
 *
 * The group is posted by the bootstrap administrator and reversed by a per-tenant checker, as the
 * single-journal reversal suites do, so the poster cannot reverse it alone.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class InterBranchReversalIntegrationTests(
    private val dsl: DSLContext,
    private val postingService: PostingService,
    private val reversals: JournalReversalService,
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val journals: JournalReadStore,
    private val transactionManager: PlatformTransactionManager,
    private val cacheInvalidator: PermissionCacheInvalidator,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
            postings,
        )
    private val schema = JournalSchemaFixture(dsl)
    private val limits = AuthorityLimitRows(dsl)
    private val grants = BreakGlassGrantFixture(dsl)

    @Test
    fun `reversing a cross-branch posting reverses every journal it wrote, mirrored exactly`() {
        val tenant = tenantWithGrant("ib-rev-group")
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))
        assertEquals(2, group.journals.size, "the posting wrote one journal per branch")

        val reversal = reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)

        assertEquals(2, reversal.journals.size, "the whole group reverses, not only the primary")
        assertEquals(
            group.journals.map { it.branchId },
            reversal.journals.map { it.branchId },
            "each reversal lands in the branch its original moved",
        )
        group.journals.zip(reversal.journals).forEach { (original, reversed) ->
            val header = journals.findJournalEntry(tenant.organisationId, reversed.journalEntryId)
            assertEquals(JournalEntryType.REVERSAL, header?.entryType)
            assertEquals(original.journalEntryId, header?.reversesJournalEntryId)
            assertMirror(tenant, original.journalEntryId, reversed.journalEntryId)
        }
        assertEquals(
            0,
            netInterBranch(tenant).compareTo(BigDecimal.ZERO),
            "the original and its reversal together net the inter-branch account to zero",
        )
        val audit =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(AUDIT_EVENT.ACTION.eq("journal.reverse"))
                .fetchOne()
        assertTrue(
            Regex(""""journalsPosted":\s*2""").containsMatchIn(audit?.metadataJsonb.toString()),
            "the audit row counts the journals the reversal wrote",
        )
    }

    @Test
    fun `reversing by the counterpart's journal gives the same group as by the primary's`() {
        val tenant = tenantWithGrant("ib-rev-counterpart")
        val branchB = interBranchBranch(tenant)
        val byPrimary = postGroup(tenant, crossLegs(tenant, branchB))
        val byCounterpart = postGroup(tenant, crossLegs(tenant, branchB))

        val viaPrimary =
            reverse(tenant, tenant.branchId, byPrimary.journals.first().journalEntryId)
        val viaCounterpart =
            reverse(tenant, tenant.branchId, byCounterpart.journals.last().journalEntryId)

        for (receipt in listOf(viaPrimary, viaCounterpart)) {
            assertEquals(
                listOf<UUID?>(tenant.branchId, branchB),
                receipt.journals.map { it.branchId },
                "both reversals cover both branches, primary first",
            )
        }
        assertEquals(
            byPrimary.journals.first().journalEntryId,
            journals
                .findJournalEntry(tenant.organisationId, viaPrimary.journalEntryId)
                ?.reversesJournalEntryId,
            "the primary's reversal names the primary",
        )
        assertEquals(
            byCounterpart.journals.last().journalEntryId,
            journals
                .findJournalEntry(
                    tenant.organisationId,
                    viaCounterpart.journals.last().journalEntryId,
                )?.reversesJournalEntryId,
            "the counterpart's reversal names the counterpart's journal",
        )
        assertEquals(
            viaCounterpart.journals.first().journalEntryId,
            viaCounterpart.journalEntryId,
            "the receipt's journal is the primary's reversal, whichever journal was named",
        )
    }

    @Test
    fun `a replayed group reversal answers the same receipt and writes no journal`() {
        val tenant = tenantWithGrant("ib-rev-replay")
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))
        val first = reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
        val journalsBefore = reversalCount(tenant, group)

        val replay = reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)

        assertTrue(replay.replayed, "the second request is answered from the first")
        assertEquals(first.journals, replay.journals, "the replay returns the same group")
        assertEquals(journalsBefore, reversalCount(tenant, group), "no journal was added")
    }

    @Test
    fun `a replayed group reversal survives losing the grant, a new group does not`() {
        val tenant = tenantWithGrant("ib-rev-revoked", grant = false)
        val assignment =
            grants.grantBreakGlass(
                tenant.organisationId,
                tenant.checker,
                AccountingPermissions.JOURNAL_POST_INTER_BRANCH,
            )
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))
        val committed = reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
        val journalsBefore = reversalCount(tenant, group)

        grants.revoke(assignment)
        cacheInvalidator.evictMembership(grants.membershipId(tenant.organisationId, tenant.checker))

        // A faithful retry of the committed reversal is answered by its replay, whatever the
        // reverser holds now: the permission is checked for a new group only (ADR 0061 B2).
        val replay = reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
        assertTrue(replay.replayed, "the retry is answered from the committed reversal")
        assertEquals(committed.journals, replay.journals, "the replay returns the same group")
        assertEquals(journalsBefore, reversalCount(tenant, group), "no journal was added")

        // A new group of the same tenant is a new claim, so the lost permission refuses it.
        val other = postGroup(tenant, crossLegs(tenant, branchB, amount = "300.00"))
        val refusal =
            assertFailsWith<MissingPermissionException> {
                reverse(tenant, tenant.branchId, other.journals.first().journalEntryId)
            }
        assertEquals(AccountingPermissions.JOURNAL_POST_INTER_BRANCH, refusal.permissionCode)
        assertEquals(0, reversalCount(tenant, other), "the new group is untouched")
    }

    @Test
    fun `a session on the counterpart's branch cannot reverse the group`() {
        val tenant = tenantWithGrant("ib-rev-session")
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))

        val mismatch =
            assertFailsWith<ForbiddenOperationException> {
                reverse(tenant, branchB, group.journals.first().journalEntryId)
            }

        assertEquals(PostingErrorCodes.REVERSAL_BRANCH_MISMATCH, mismatch.code)
        assertEquals(0, reversalCount(tenant, group), "the group is untouched")
    }

    @Test
    fun `a reverser without journal post inter-branch is refused and writes nothing`() {
        val tenant = tenantWithGrant("ib-rev-permission", grant = false)
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))

        val refusal =
            assertFailsWith<MissingPermissionException> {
                reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
            }

        assertEquals(AccountingPermissions.JOURNAL_POST_INTER_BRANCH, refusal.permissionCode)
        assertEquals(0, reversalCount(tenant, group), "the group is untouched")
    }

    @Test
    fun `a suspended counterpart branch refuses the group reversal and writes nothing`() {
        val tenant = tenantWithGrant("ib-rev-suspended")
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))
        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "SUSPENDED")
            .where(BRANCH.ID.eq(branchB))
            .execute()

        val refusal =
            assertFailsWith<ConflictException> {
                reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
            }

        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, refusal.code)
        assertEquals(0, reversalCount(tenant, group), "the group is untouched")
    }

    @Test
    fun `the reverser's limit is judged on the group's largest journal, not the primary`() {
        val tenant = tenantWithGrant("ib-rev-limit")
        val branchB = interBranchBranch(tenant)
        // The primary totals 100; the counterpart's journal totals 1000, over the 500 limit.
        val group =
            postGroup(
                tenant,
                listOf(
                    leg(tenant.creditAccountId, PostingSide.CREDIT, "100.00"),
                    leg(tenant.debitAccountId, PostingSide.DEBIT, "100.00"),
                    leg(tenant.debitAccountId, PostingSide.DEBIT, "1000.00", branchB),
                    leg(tenant.creditAccountId, PostingSide.CREDIT, "1000.00", branchB),
                ),
            )
        limits.approved(
            LimitRow(
                organisation = tenant.organisationId,
                subject = tenant.checker,
                operationClass = AuthorityOperationClass.JOURNAL_REVERSE,
                amount = "500.00",
                from = tenant.businessDate,
                proposedBy = limits.newUser(),
                decidedBy = limits.newUser(),
                subjectType = AuthoritySubjectType.USER,
            ),
        )

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
        assertEquals(0, reversalCount(tenant, group), "the refusal writes no reversal")
    }

    @Test
    fun `a correction of a group is admitted only once every journal of it is reversed`() {
        val tenant = tenantWithGrant("ib-rev-correction")
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))

        val refusal =
            assertFailsWith<ConflictException> {
                correct(tenant, group.postingRequestId)
            }
        assertEquals(PostingErrorCodes.CORRECTION_TARGET_NOT_REVERSED, refusal.code)

        reverse(tenant, tenant.branchId, group.journals.first().journalEntryId)
        val correction = correct(tenant, group.postingRequestId)

        assertEquals(1, correction.journals.size, "the correction is an ordinary posting")
    }

    @Test
    fun `a group reversal that fails after its journals were written leaves nothing behind`() {
        val tenant = tenantWithGrant("ib-rev-rollback")
        val branchB = interBranchBranch(tenant)
        val group = postGroup(tenant, crossLegs(tenant, branchB))
        val harness =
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

        harness.assertRollsBackAtomically(IllegalStateException::class) {
            fx.inContext(tenant, tenant.checker) {
                postings.execute("failing group reversal") {
                    reversals.reverse(
                        fx.command(tenant, group.journals.first().journalEntryId, "Undo"),
                    )
                    error("simulated failure after the group's journals were written")
                }
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** A tenant whose checker holds `journal.reverse`, and inter-branch unless [grant] is false. */
    private fun tenantWithGrant(
        label: String,
        grant: Boolean = true,
    ): JournalReversalFixture.Tenant {
        val tenant = fx.provisionTenant(label)
        if (grant) {
            fx.grantDirectly(
                tenant.organisationId,
                tenant.checker,
                AccountingPermissions.JOURNAL_POST_INTER_BRANCH,
            )
        }
        return tenant
    }

    /** A second branch of the tenant, and its INTER_BRANCH account, which every group needs. */
    private fun interBranchBranch(tenant: JournalReversalFixture.Tenant): UUID {
        val branchB = schema.insertBranch(tenant.organisationId, "IB-B")
        val account = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
        return branchB
    }

    /** Origin credits [amount] to the liability; [branchB] debits it to the asset, and back. */
    private fun crossLegs(
        tenant: JournalReversalFixture.Tenant,
        branchB: UUID,
        amount: String = "500.00",
    ) = listOf(
        leg(tenant.creditAccountId, PostingSide.CREDIT, amount),
        leg(tenant.debitAccountId, PostingSide.DEBIT, amount, branchB),
    )

    private fun leg(
        account: UUID,
        side: PostingSide,
        amount: String,
        branch: UUID? = null,
    ) = PostingLeg(
        accountId = account,
        side = side,
        amount = MonetaryAmount(BigDecimal(amount), KES),
        subledgerReference = if (branch == null) "SAV-0001" else null,
        branchId = branch,
    )

    /** Posts a cross-branch request from the head office, as the bootstrap administrator. */
    private fun postGroup(
        tenant: JournalReversalFixture.Tenant,
        legs: List<PostingLeg>,
    ): PostingReceipt {
        val reference = "ib-rev-${uuidV7()}"
        val origin = legs.first { it.branchId == null }.amount
        val facts =
            listOf(FinancialFact("AMOUNT", origin)) +
                legs.mapNotNull { it.branchId }.distinct().map { branch ->
                    FinancialFact(
                        "AMOUNT",
                        legs.first { it.branchId == branch }.amount,
                        branchId = branch,
                    )
                }
        return fx.inContext(tenant, JournalReversalFixture.MAKER) {
            postings.execute("Posting a cross-branch scenario") {
                engine.post(
                    LedgerPostingRequest(
                        context =
                            AccountingContext(
                                tenant.organisationId,
                                tenant.branchId,
                                JournalReversalFixture.MAKER,
                            ),
                        source =
                            AccountingSourceReference(
                                "savings",
                                "SAVINGS_DEPOSIT",
                                uuidV7(),
                                reference,
                            ),
                        eventCode = "SAVINGS_DEPOSIT",
                        entryType = JournalEntryType.STANDARD,
                        narrative = "Cross-branch deposit",
                        dates = PostingDateRequest(),
                        financialFacts = facts,
                    ),
                ) { ResolvedLegs(legs, null) }
            }
        }
    }

    /** A correction of [targetRequestId], posted from the head office. */
    private fun correct(
        tenant: JournalReversalFixture.Tenant,
        targetRequestId: UUID,
    ): PostingReceipt =
        fx.inContext(tenant, JournalReversalFixture.MAKER) {
            postings.execute("Posting a correction") {
                fx.postExplicit(
                    tenant,
                    "ib-correction-${uuidV7()}",
                    "100.00",
                    corrects = targetRequestId,
                )
            }
        }

    /** Reverses [journalEntryId] as the checker, from a session in [branch]. */
    private fun reverse(
        tenant: JournalReversalFixture.Tenant,
        branch: UUID,
        journalEntryId: UUID,
    ): PostingReceipt =
        inBranch(tenant, branch) {
            postingService.reverse(
                ReversePostingCommand(
                    context = AccountingContext(tenant.organisationId, branch, tenant.checker),
                    originalJournalEntryId = journalEntryId,
                    reason = "Inter-branch correction",
                    dates = PostingDateRequest(),
                ),
            )
        }

    private fun <T> inBranch(
        tenant: JournalReversalFixture.Tenant,
        branch: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(tenant.organisationId),
                branch = BranchContext(branch),
                actor = ActorContext(tenant.checker, null, null, null),
            ),
        ) { withRequestContext(block) }

    /**
     * Asserts that reversal [reversalId] mirrors original [originalId] line by line: the same
     * account, the same amounts and rate, and the opposite side.
     */
    private fun assertMirror(
        tenant: JournalReversalFixture.Tenant,
        originalId: UUID,
        reversalId: UUID,
    ) {
        val original = journals.findJournalLines(tenant.organisationId, originalId)
        val reversed = journals.findJournalLines(tenant.organisationId, reversalId)
        assertEquals(original.size, reversed.size, "every line is mirrored")
        original.zip(reversed).forEach { (line, mirror) ->
            assertEquals(line.accountId, mirror.accountId)
            assertEquals(line.amount, mirror.amount)
            assertEquals(line.functionalAmount, mirror.functionalAmount)
            assertEquals(line.exchangeRate, mirror.exchangeRate)
            assertEquals(
                if (line.side == PostingSide.DEBIT) PostingSide.CREDIT else PostingSide.DEBIT,
                mirror.side,
            )
        }
    }

    /** Every reversal journal of the group's originals. */
    private fun reversalCount(
        tenant: JournalReversalFixture.Tenant,
        group: PostingReceipt,
    ): Int = group.journals.sumOf { fx.reversalsOf(tenant, it.journalEntryId) }

    /** The functional net of the tenant's INTER_BRANCH lines: debits less credits. */
    private fun netInterBranch(tenant: JournalReversalFixture.Tenant): BigDecimal =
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
        const val KES = "KES"
    }
}
