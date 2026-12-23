package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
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
import kotlin.test.assertNotNull

/**
 * What an account must be rid of before it can be withdrawn (#368: COA-07, PST-08).
 *
 * Deactivation is refused while the account has a live child, is named by a manual-journal draft
 * that could still post, or carries a balance; each has its own code, and each is checked under the
 * account's exclusive row lock. It must not contradict #357's relaxation, under which a journal
 * that touched an account deactivated since can still be reversed: the last scenario deactivates
 * an account that has history and reverses a journal onto it afterwards.
 *
 * The actor is the bootstrap administrator, who holds `gl_account.deactivate` through
 * `TENANT_ADMIN`; the accounts are inserted `ACTIVE` with no approval on record, so the
 * different-actor rule has no approver to refuse and nothing here can be explained by it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class GlAccountDeactivationPreconditionsIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val sets: AccountMappingSetService,
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    private val postingService: PostingService,
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = JournalReversalFixture(dsl, engine, tenants, schema, postings)

    // ---- children ---------------------------------------------------------------------------

    @Test
    fun `a header with a live child is refused, and a withdrawn child lets it go`() {
        val tenant = fx.provisionTenant("deactivate-children")
        val header = activeHeader(tenant, "1000")
        val child =
            fx.inContext(tenant, MAKER) {
                chart.create(postable(tenant, "1100", parent = header))
            }

        listOf(
            GlAccountStatus.DRAFT,
            GlAccountStatus.PENDING_APPROVAL,
            GlAccountStatus.ACTIVE,
        ).forEach { status ->
            setStatus(child.id, status)

            val failure =
                assertFailsWith<ConflictException>("a $status child must keep its parent in use") {
                    deactivate(tenant, header)
                }

            assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_CHILDREN, failure.code, "$status")
            assertEquals(GlAccountStatus.ACTIVE, statusOf(tenant, header))
        }

        setStatus(child.id, GlAccountStatus.INACTIVE)
        deactivate(tenant, header)

        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant, header))
    }

    // ---- open drafts ------------------------------------------------------------------------

    @Test
    fun `an account named by a draft or pending manual journal is refused`() {
        val tenant = fx.provisionTenant("deactivate-drafts")
        val account = schema.insertAccount(tenant.organisationId, "1100", "ASSET")

        listOf("DRAFT", "PENDING_APPROVAL").forEach { status ->
            val draft = insertManualJournal(tenant, account, status)

            val failure =
                assertFailsWith<ConflictException>("a $status draft is work in flight") {
                    deactivate(tenant, account)
                }

            assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_DRAFTS, failure.code, status)
            assertEquals(GlAccountStatus.ACTIVE, statusOf(tenant, account))
            cancel(draft)
        }
    }

    @Test
    fun `a cancelled or posted manual journal does not hold an account`() {
        val tenant = fx.provisionTenant("deactivate-finished-drafts")
        val account = schema.insertAccount(tenant.organisationId, "1100", "ASSET")
        insertManualJournal(tenant, account, "CANCELLED")
        // A posted draft names a real journal; one from this tenant stands in for it. The account
        // is not on that journal's lines, so the balance is nothing but the point is the status.
        val journal = fx.postOriginal(tenant)
        insertManualJournal(tenant, account, "POSTED", journalEntryId = journal.journalEntryId)

        deactivate(tenant, account)

        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant, account))
    }

    // ---- balances ---------------------------------------------------------------------------

    @Test
    fun `an account carrying a balance is refused, whichever side it sits on`() {
        val tenant = fx.provisionTenant("deactivate-balance")
        fx.postOriginal(tenant)

        // 1010 was debited and 2010 credited: an open position on each side.
        listOf(tenant.debitAccountId, tenant.creditAccountId).forEach { account ->
            val failure = assertFailsWith<ConflictException> { deactivate(tenant, account) }

            assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, failure.code)
            assertEquals(GlAccountStatus.ACTIVE, statusOf(tenant, account))
        }
    }

    @Test
    fun `an account whose journal was reversed has a zero balance and may be withdrawn`() {
        // The positive control for the refusal above, and the path the refusal points to: settle
        // the position by reversal, then withdraw. The account keeps its lines; what it no longer
        // has is a balance.
        val tenant = fx.provisionTenant("deactivate-settled")
        val original = fx.postOriginal(tenant)
        assertFailsWith<ConflictException> { deactivate(tenant, tenant.debitAccountId) }

        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(fx.command(tenant, original.journalEntryId, "Booked in error"))
        }
        deactivate(tenant, tenant.debitAccountId)

        assertEquals(
            GlAccountStatus.INACTIVE,
            statusOf(tenant, tenant.debitAccountId),
        )
    }

    @Test
    fun `an account with no history at all may be withdrawn`() {
        val tenant = fx.provisionTenant("deactivate-clean")
        val account = schema.insertAccount(tenant.organisationId, "1100", "ASSET")

        deactivate(tenant, account)

        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant, account))
    }

    // ---- #357 --------------------------------------------------------------------------------

    @Test
    fun `withdrawing an account does not stop a journal on it being reversed afterwards`() {
        // #357 lets a reversal name an account deactivated since. These preconditions must not
        // make that unreachable: an account whose balance nets to zero across two journals is
        // withdrawn, and one of the two is then reversed onto it. The reversal is the only thing
        // an inactive account still takes, and the position it re-opens is what the correction
        // is for.
        val tenant = fx.provisionTenant("deactivate-then-reverse")
        val first = fx.postOriginal(tenant)
        postFlipped(tenant)
        deactivate(tenant, tenant.debitAccountId)

        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(fx.command(tenant, first.journalEntryId, "Wrong day"))
        }

        assertEquals(1, fx.reversalsOf(tenant, first.journalEntryId))
        assertEquals(
            GlAccountStatus.INACTIVE,
            statusOf(tenant, tenant.debitAccountId),
            "the reversal re-opens a balance on an inactive account; it does not reactivate it",
        )
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun statusOf(
        tenant: JournalReversalFixture.Tenant,
        accountId: UUID,
    ) = accounts.findById(tenant.organisationId, accountId)?.status

    // ---- mapping sets -----------------------------------------------------------------------

    @Test
    fun `an account an approved mapping set maps is refused, a draft-mapped one is not`() {
        val tenant = fx.provisionTenant("deactivate-mapping")
        val mapped = schema.insertAccount(tenant.organisationId, "1100", "ASSET")
        val drafted = schema.insertAccount(tenant.organisationId, "1200", "ASSET")
        val approver = fx.newChecker("mapping-approver-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(tenant.organisationId, approver)

        val set = fx.inContext(tenant, MAKER) { sets.create(mappingSet(tenant, mapped)) }
        fx.inContext(tenant, MAKER) {
            sets.submit(AccountMappingSetDecisionCommand(tenant.organisationId, MAKER, set.id))
        }
        fx.inContext(tenant, approver) {
            sets.approve(AccountMappingSetDecisionCommand(tenant.organisationId, approver, set.id))
        }
        fx.inContext(tenant, MAKER) { sets.create(mappingSet(tenant, drafted)) }

        val failure =
            assertFailsWith<ConflictException> { deactivate(tenant, mapped) }
        assertEquals(PostingErrorCodes.GL_ACCOUNT_REFERENCED_BY_MAPPING_SET, failure.code)
        assertEquals(GlAccountStatus.ACTIVE, statusOf(tenant, mapped))

        deactivate(tenant, drafted)
        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant, drafted))
    }

    private fun mappingSet(
        tenant: JournalReversalFixture.Tenant,
        account: UUID,
    ) = CreateAccountMappingSetCommand(
        organisationId = tenant.organisationId,
        actorId = MAKER,
        code = "DEACT-${UUID.randomUUID().toString().take(8).uppercase()}",
        name = "Deactivation",
        description = null,
        mappings = listOf(AccountMapping(AccountRole.CASH, account)),
    )

    private fun deactivate(
        tenant: JournalReversalFixture.Tenant,
        accountId: UUID,
    ) {
        fx.inContext(tenant, MAKER) {
            lifecycle.deactivate(
                GlAccountTransitionCommand(tenant.organisationId, accountId, MAKER, "Retired"),
            )
        }
    }

    /** A header created through the service and approved, so a child may be placed under it. */
    private fun activeHeader(
        tenant: JournalReversalFixture.Tenant,
        code: String,
    ): UUID {
        val header =
            fx.inContext(tenant, MAKER) {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = MAKER,
                        code = AccountCode(code),
                        name = "Header $code",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.HEADER,
                    ),
                )
            }
        setStatus(header.id, GlAccountStatus.ACTIVE)
        return header.id
    }

    private fun postable(
        tenant: JournalReversalFixture.Tenant,
        code: String,
        parent: UUID?,
    ) = CreateGlAccountCommand(
        organisationId = tenant.organisationId,
        actorId = MAKER,
        code = AccountCode(code),
        name = "Account $code",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        parentAccountId = parent,
    )

    private fun setStatus(
        accountId: UUID,
        status: GlAccountStatus,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, status.name)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }

    /** A draft header with one line naming [accountId], inserted with the given status. */
    private fun insertManualJournal(
        tenant: JournalReversalFixture.Tenant,
        accountId: UUID,
        status: String,
        journalEntryId: UUID? = null,
    ): UUID {
        val now = OffsetDateTime.now()
        val journal =
            requireNotNull(
                dsl
                    .insertInto(MANUAL_JOURNAL)
                    .set(MANUAL_JOURNAL.ORGANISATION_ID, tenant.organisationId)
                    .set(MANUAL_JOURNAL.TITLE, "Adjustment")
                    .set(MANUAL_JOURNAL.NARRATIVE, "Correct a mis-posting")
                    .set(MANUAL_JOURNAL.STATUS, status)
                    .set(MANUAL_JOURNAL.JOURNAL_ENTRY_ID, journalEntryId)
                    .set(MANUAL_JOURNAL.CREATED_AT, now)
                    .set(MANUAL_JOURNAL.UPDATED_AT, now)
                    .returning(MANUAL_JOURNAL.ID)
                    .fetchOne()
                    ?.id,
            )
        dsl
            .insertInto(MANUAL_JOURNAL_LINE)
            .set(MANUAL_JOURNAL_LINE.ORGANISATION_ID, tenant.organisationId)
            .set(MANUAL_JOURNAL_LINE.MANUAL_JOURNAL_ID, journal)
            .set(MANUAL_JOURNAL_LINE.LINE_NUMBER, 1)
            .set(MANUAL_JOURNAL_LINE.GL_ACCOUNT_ID, accountId)
            .set(MANUAL_JOURNAL_LINE.DIRECTION, "DEBIT")
            .set(MANUAL_JOURNAL_LINE.AMOUNT, BigDecimal("10.00"))
            .set(MANUAL_JOURNAL_LINE.CURRENCY_CODE, "KES")
            .set(MANUAL_JOURNAL_LINE.CREATED_AT, now)
            .set(MANUAL_JOURNAL_LINE.UPDATED_AT, now)
            .execute()
        return journal
    }

    /** Moves a draft the test inserted to `CANCELLED`, so the next status starts from clean. */
    private fun cancel(journalId: UUID) {
        assertNotNull(
            dsl
                .update(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.STATUS, "CANCELLED")
                .where(MANUAL_JOURNAL.ID.eq(journalId))
                .returning(MANUAL_JOURNAL.ID)
                .fetchOne(),
        )
    }

    /** The mirror of [JournalReversalFixture.postOriginal]: credits 1010 and debits 2010. */
    private fun postFlipped(tenant: JournalReversalFixture.Tenant) =
        fx.inContext(tenant, MAKER) {
            postings.execute("Posting the offsetting journal") {
                engine.post(
                    LedgerPostingRequest(
                        context = AccountingContext(tenant.organisationId, tenant.branchId, MAKER),
                        source =
                            AccountingSourceReference(
                                "savings",
                                "SAVINGS_WITHDRAWAL",
                                uuidV7(),
                                "wd-${uuidV7()}",
                            ),
                        eventCode = "SAVINGS_WITHDRAWAL",
                        entryType = JournalEntryType.STANDARD,
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(
                                tenant.creditAccountId,
                                PostingSide.DEBIT,
                                fx.kes("500.00"),
                                "Withdrawal",
                            ),
                            PostingLeg(
                                tenant.debitAccountId,
                                PostingSide.CREDIT,
                                fx.kes("500.00"),
                                "Cash out",
                            ),
                        ),
                        null,
                    )
                }
            }
        }

    private companion object {
        /** The `V3` bootstrap administrator: `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = JournalReversalFixture.MAKER
    }
}
