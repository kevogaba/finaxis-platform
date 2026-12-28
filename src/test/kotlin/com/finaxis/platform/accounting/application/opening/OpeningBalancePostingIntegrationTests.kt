package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ManualJournalFixture
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH_TRANSITION_LOG
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An approved opening batch posts through the engine as `OPENING` journals and is reversed only
 * before trading, against PostgreSQL through the production wiring (#520, ADR 0061 D4, D5, B4). The
 * maker and the approver are different people, the reversal is break-glass with a reason, and the
 * approver may not reverse. Every act runs in the posting boundary, which is the route's
 * `SERIALIZABLE` transaction.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// The suite holds one act's refusals and races, which share the fixtures the class wires.
@Suppress("LongParameterList", "LargeClass") // the services and beans it drives, one each
class OpeningBalancePostingIntegrationTests(
    private val preparation: OpeningBatchPreparationService,
    private val posting: OpeningBatchPostingService,
    private val boundary: PostingTransactionBoundary,
    private val ledger: JournalReadStore,
    private val manual: com.finaxis.platform.accounting.application.manual.ManualJournalService,
    private val dsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))
    private val equityByOrganisation = HashMap<UUID, UUID>()

    @Test
    fun `an approved batch posts one opening journal and is recorded as posted`() {
        val tenant = provision("opening-approve")
        val batch = submitted(tenant, "100")

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        assertEquals(tenant.checker, posted.batch.decidedBy)
        assertEquals(posted.receipt.postingRequestId, posted.batch.postingRequestId)
        val group =
            ledger.findJournalEntriesForRequest(
                tenant.organisationId,
                posted.receipt.postingRequestId,
            )
        assertEquals(1, group.size)
        assertEquals(JournalEntryType.OPENING, group.single().entryType)
        assertEquals(
            2,
            dsl.fetchCount(
                OPENING_BALANCE_BATCH_TRANSITION_LOG,
                OPENING_BALANCE_BATCH_TRANSITION_LOG.ENTITY_ID.eq(batch.id),
            ),
            "the submit and the approval are the two transitions; the create is not one",
        )
        assertEquals(1, auditCount(tenant, "opening_balance.approve"))
    }

    @Test
    fun `the maker may not approve their own batch`() {
        val tenant = provision("opening-self-approve")
        val batch = submitted(tenant, "100")

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(tenant, tenant.maker, batch.id)
            }

        assertEquals(PostingErrorCodes.OPENING_BATCH_SELF_APPROVAL, refusal.code)
        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batch.id))
        assertEquals(0, journalCount(tenant))
    }

    @Test
    fun `a rejection returns the batch to draft with its reason, for the maker to amend`() {
        val tenant = provision("opening-reject")
        val batch = submitted(tenant, "100")

        val rejected =
            boundary.execute("opening reject") {
                fx.inContext(tenant, tenant.checker) {
                    posting.reject(context(tenant, tenant.checker), batch.id, "Wrong cash figure")
                }
            }

        assertEquals(OpeningBatchStatus.DRAFT, rejected.status)
        assertEquals("Wrong cash figure", rejected.statusReason)
        assertEquals(0, journalCount(tenant))
        val amended =
            fx.inContext(tenant, tenant.maker) {
                preparation.amend(context(tenant), batch.id, null, "Corrected", rejected.rowVersion)
            }
        assertEquals("Corrected", amended.description)
    }

    @Test
    fun `a rejection without a reason is refused and the batch stays pending`() {
        val tenant = provision("opening-reject-reason")
        val batch = submitted(tenant, "100")

        val refusal =
            assertFailsWith<InvalidOperationException> {
                boundary.execute("opening reject") {
                    fx.inContext(tenant, tenant.checker) {
                        posting.reject(context(tenant, tenant.checker), batch.id, " ")
                    }
                }
            }

        assertEquals(PostingErrorCodes.OPENING_REJECT_REASON_REQUIRED, refusal.code)
        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batch.id))
    }

    @Test
    fun `an administrator reverses a posted batch before trading, and a new batch may follow`() {
        val tenant = provision("opening-reverse")
        val posted = approve(tenant, tenant.checker, submitted(tenant, "100").id)
        val administrator = fx.newAdministrator(tenant, "opening-reverser")

        val reversed =
            boundary.execute("opening reverse") {
                fx.inContext(tenant, administrator) {
                    posting.reverse(
                        context(tenant, administrator),
                        posted.batch.id,
                        "Figures restated",
                    )
                }
            }

        assertEquals(OpeningBatchStatus.REVERSED, reversed.batch.status)
        assertNotNull(reversed.batch.reversalPostingRequestId)
        val reversals =
            ledger.findReversalIds(
                tenant.organisationId,
                ledger
                    .findJournalEntriesForRequest(
                        tenant.organisationId,
                        posted.receipt.postingRequestId,
                    ).map { it.id },
            )
        assertEquals(1, reversals.size)
        assertEquals(1, auditCount(tenant, "opening_balance.reverse"))
        val next =
            fx.inContext(tenant, tenant.maker) {
                preparation.create(context(tenant), null, "Second attempt")
            }
        assertEquals(OpeningBatchStatus.DRAFT, next.status)
    }

    @Test
    fun `the approver may not reverse the batch they approved`() {
        val tenant = provision("opening-approver-reverse")
        val posted = approve(tenant, tenant.checker, submitted(tenant, "100").id)
        fx.grantDirectly(
            tenant.organisationId,
            tenant.checker,
            AccountingPermissions.OPENING_BALANCE_REVERSE,
        )

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                boundary.execute("opening reverse") {
                    fx.inContext(tenant, tenant.checker) {
                        posting.reverse(context(tenant, tenant.checker), posted.batch.id, "Mine")
                    }
                }
            }

        assertEquals(PostingErrorCodes.OPENING_BATCH_SELF_REVERSAL, refusal.code)
        assertEquals(OpeningBatchStatus.POSTED, status(posted.batch.id))
    }

    @Test
    fun `a reversal by a person with no break-glass permission is refused`() {
        val tenant = provision("opening-no-break-glass")
        val posted = approve(tenant, tenant.checker, submitted(tenant, "100").id)

        // The fixture's maker is the seeded administrator, who holds the break-glass code, so the
        // refused actor is a user with no membership of the tenant at all.
        val outsider = fx.newUser("opening-outsider")
        assertFailsWith<ApplicationException> {
            boundary.execute("opening reverse") {
                fx.inContext(tenant, outsider) {
                    posting.reverse(context(tenant, outsider), posted.batch.id, "Mine")
                }
            }
        }

        assertEquals(OpeningBatchStatus.POSTED, status(posted.batch.id))
        assertEquals(0, auditCount(tenant, "opening_balance.reverse", "SUCCESS"))
        assertEquals(1, auditCount(tenant, "opening_balance.reverse", "DENIED"))
    }

    @Test
    fun `a reversal without a reason is refused`() {
        val tenant = provision("opening-reverse-reason")
        val posted = approve(tenant, tenant.checker, submitted(tenant, "100").id)
        val administrator = fx.newAdministrator(tenant, "opening-reason-admin")

        val refusal =
            assertFailsWith<InvalidOperationException> {
                boundary.execute("opening reverse") {
                    fx.inContext(tenant, administrator) {
                        posting.reverse(context(tenant, administrator), posted.batch.id, "")
                    }
                }
            }

        assertEquals(PostingErrorCodes.OPENING_REVERSAL_REASON_REQUIRED, refusal.code)
        assertEquals(OpeningBatchStatus.POSTED, status(posted.batch.id))
    }

    @Test
    fun `a batch across two branches posts one journal per branch, each carrying its branch`() {
        val tenant = provision("opening-two-branches")
        val branchA = schema.insertBranch(tenant.organisationId, "BRA")
        val branchB = schema.insertBranch(tenant.organisationId, "BRB")
        interBranchAccount(tenant)
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "Two branches")
                preparation
                    .replaceLines(
                        context,
                        draft.id,
                        branchPair(tenant, branchA, "100", first = 1) +
                            branchPair(tenant, branchB, "40", first = 3),
                        draft.rowVersion,
                    ).let { preparation.submit(context, it.id) }
            }

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        assertEquals(
            setOf(branchA, branchB),
            posted.receipt.journals
                .mapNotNull { it.branchId }
                .toSet(),
            "each branch's lines are one journal of that branch",
        )
        assertEquals(2, posted.receipt.journals.size)
        // Each branch nets to zero, so neither needs a balancing leg: exactly its own pair.
        val journalOfA = posted.receipt.journals.single { it.branchId == branchA }
        val journalOfB = posted.receipt.journals.single { it.branchId == branchB }
        assertLines(
            tenant,
            journalOfA.journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "100"),
            exact(equityByOrganisation.getValue(tenant.organisationId), PostingSide.CREDIT, "100"),
        )
        assertLines(
            tenant,
            journalOfB.journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "40"),
            exact(equityByOrganisation.getValue(tenant.organisationId), PostingSide.CREDIT, "40"),
        )
    }

    @Test
    fun `head office and two branches post three journals, head office first`() {
        val tenant = provision("opening-three-journals")
        val branchA = schema.insertBranch(tenant.organisationId, "BRH")
        val branchB = schema.insertBranch(tenant.organisationId, "BRI")
        val interBranch = interBranchAccount(tenant)
        val equityAccount = equity(tenant)
        val posted = approve(tenant, tenant.checker, threeJournalBatch(tenant, branchA, branchB))

        val journals = posted.receipt.journals
        assertEquals(3, journals.size)
        assertNull(journals.first().branchId, "the head office journal is the primary, first")
        val headOffice = journals.first().journalEntryId
        assertLines(
            tenant,
            headOffice,
            exact(equityAccount, PostingSide.CREDIT, "140"),
            exact(interBranch, PostingSide.DEBIT, "140"),
        )
        assertLines(
            tenant,
            journals.single { it.branchId == branchA }.journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "100"),
            exact(interBranch, PostingSide.CREDIT, "100"),
        )
        assertLines(
            tenant,
            journals.single { it.branchId == branchB }.journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "40"),
            exact(interBranch, PostingSide.CREDIT, "40"),
        )
    }

    @Test
    fun `reversing three journals mirrors every line and nets every account to zero`() {
        val tenant = provision("opening-three-reversal")
        val branchA = schema.insertBranch(tenant.organisationId, "BRJ")
        val branchB = schema.insertBranch(tenant.organisationId, "BRK")
        val interBranch = interBranchAccount(tenant)
        val equityAccount = equity(tenant)
        val batchId = threeJournalBatch(tenant, branchA, branchB)
        val posted = approve(tenant, tenant.checker, batchId)
        val administrator = fx.newAdministrator(tenant, "opening-three-reverser")

        val reversed =
            boundary.execute("opening reverse") {
                fx.inContext(tenant, administrator) {
                    posting.reverse(context(tenant, administrator), batchId, "Restated")
                }
            }

        // The mirror of every journal: each side flipped, the same branch, the same amounts.
        assertEquals(3, reversed.receipt.journals.size)
        assertLines(
            tenant,
            reversed.receipt.journals
                .first()
                .journalEntryId,
            exact(equityAccount, PostingSide.DEBIT, "140"),
            exact(interBranch, PostingSide.CREDIT, "140"),
        )
        val everyJournal =
            posted.receipt.journals.map { it.journalEntryId } +
                reversed.receipt.journals.map { it.journalEntryId }
        assertNetsToZero(tenant, everyJournal)
    }

    /**
     * A submitted batch of head office and two branches: branch A and branch B each debit cash
     * more than they credit, and head office holds the credit of 140 that balances them, so each
     * journal needs its inter-branch leg. Returns the batch id.
     */
    private fun threeJournalBatch(
        tenant: ManualJournalFixture.Tenant,
        branchA: UUID,
        branchB: UUID,
    ): UUID {
        val equityAccount = equity(tenant)
        return fx.inContext(tenant, tenant.maker) {
            val context = context(tenant)
            val draft = preparation.create(context, null, "Three journals")
            val lines =
                listOf(
                    line(1, tenant.cashAccountId, PostingSide.DEBIT, "100", branchA),
                    line(2, tenant.cashAccountId, PostingSide.DEBIT, "40", branchB),
                    line(3, equityAccount, PostingSide.CREDIT, "140", null),
                )
            preparation
                .replaceLines(context, draft.id, lines, draft.rowVersion)
                .let { preparation.submit(context, it.id) }
                .id
        }
    }

    @Test
    fun `a branch whose own net is not zero is refused without the inter-branch account`() {
        val tenant = provision("opening-inter-branch-missing")
        val branchA = schema.insertBranch(tenant.organisationId, "BRC")
        val refusal =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Unbalanced branch")
                    val lines =
                        listOf(
                            line(1, tenant.cashAccountId, PostingSide.DEBIT, "100", branchA),
                            line(2, equity(tenant), PostingSide.CREDIT, "100", null),
                        )
                    preparation
                        .replaceLines(context, draft.id, lines, draft.rowVersion)
                        .let { preparation.submit(context, it.id) }
                }
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING, refusal.code)
    }

    @Test
    fun `a branch net is balanced through the inter-branch account and the batch posts`() {
        val tenant = provision("opening-inter-branch")
        val branchA = schema.insertBranch(tenant.organisationId, "BRD")
        val interBranch = interBranchAccount(tenant)
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "Inter-branch")
                // Branch A's own net is not zero, so the tenant's inter-branch account must exist.
                val lines =
                    listOf(
                        line(1, tenant.cashAccountId, PostingSide.DEBIT, "100", branchA),
                        line(2, equity(tenant), PostingSide.CREDIT, "100", null),
                    )
                preparation
                    .replaceLines(context, draft.id, lines, draft.rowVersion)
                    .let { preparation.submit(context, it.id) }
            }

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        // Branch A's journal balances its own debit with an inter-branch credit; head office
        // holds the equity credit and the matching inter-branch debit.
        assertLines(
            tenant,
            posted.receipt.journals
                .single { it.branchId == branchA }
                .journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "100"),
            exact(interBranch, PostingSide.CREDIT, "100"),
        )
        assertLines(
            tenant,
            posted.receipt.journals
                .single { it.branchId == null }
                .journalEntryId,
            exact(equity(tenant), PostingSide.CREDIT, "100"),
            exact(interBranch, PostingSide.DEBIT, "100"),
        )
    }

    @Test
    fun `a foreign-currency line posts at its declared rate`() {
        val tenant = provision("opening-foreign-ok")
        val usdCash = fx.manualAccount(tenant.organisationId, "1030", "ASSET", "USD")
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "Foreign")
                val lines =
                    listOf(
                        foreign(1, usdCash, PostingSide.DEBIT, "10.00", "129.50"),
                        line(2, equity(tenant), PostingSide.CREDIT, "1295.00", null),
                    )
                preparation
                    .replaceLines(context, draft.id, lines, draft.rowVersion)
                    .let { preparation.submit(context, it.id) }
            }

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        assertEquals(1, posted.receipt.journals.size)
        assertLines(
            tenant,
            posted.receipt.journals
                .single()
                .journalEntryId,
            // 10.00 USD at 129.50 is 1,295.00 KES: the functional amount is the product, and the
            // declared rate is carried on the line.
            exact(usdCash, PostingSide.DEBIT, "10.00", functional = "1295.00", rate = "129.50"),
            exact(equity(tenant), PostingSide.CREDIT, "1295.00"),
        )
    }

    @Test
    fun `a foreign line that does not balance in the functional currency is refused at submit`() {
        val tenant = provision("opening-foreign-unbalanced")
        val usdCash = fx.manualAccount(tenant.organisationId, "1031", "ASSET", "USD")
        val refusal =
            assertFailsWith<ApplicationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Foreign off by a cent")
                    val lines =
                        listOf(
                            foreign(1, usdCash, PostingSide.DEBIT, "10.00", "129.50"),
                            line(2, equity(tenant), PostingSide.CREDIT, "1295.01", null),
                        )
                    preparation
                        .replaceLines(context, draft.id, lines, draft.rowVersion)
                        .let { preparation.submit(context, it.id) }
                }
            }

        assertEquals(PostingErrorCodes.OPENING_BATCH_UNBALANCED, refusal.code)
    }

    @Test
    fun `a foreign line whose residue is half a unit or more is refused at submit`() {
        val tenant = provision("opening-residue-refused")
        val usdCash = fx.manualAccount(tenant.organisationId, "1034", "ASSET", "USD")
        val rounding = fxRoundingAccount(tenant)
        // 1.00 USD at 100.0051 is 100.0051 functional, rounded to 100.01. Against 100.00 of equity
        // the pre-rounding difference is 0.0051, at or above the half unit, so the difference is
        // a real one and not a rounding residue: the one FX_ROUNDING line must not carry it.
        val refusal =
            assertFailsWith<ApplicationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Residue")
                    val lines =
                        listOf(
                            foreign(1, usdCash, PostingSide.DEBIT, "1.00", "100.0051"),
                            line(2, equity(tenant), PostingSide.CREDIT, "100.00", null),
                            line(3, rounding, PostingSide.CREDIT, "0.01", null),
                        )
                    preparation
                        .replaceLines(context, draft.id, lines, draft.rowVersion)
                        .let { preparation.submit(context, it.id) }
                }
            }

        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, refusal.code)
        assertEquals(0, journalCount(tenant))
    }

    @Test
    fun `two foreign lines whose residue is under half a unit post with one FX_ROUNDING line`() {
        val tenant = provision("opening-residue-admitted")
        val usdCash = fx.manualAccount(tenant.organisationId, "1035", "ASSET", "USD")
        val usdPayable = fx.manualAccount(tenant.organisationId, "2035", "LIABILITY", "USD")
        val rounding = fxRoundingAccount(tenant)
        // Debit 100.0049 rounds to 100.00 and credit 100.0051 rounds to 100.01: before rounding
        // the sides differ by 0.0002, under the half unit, so the one-cent residue is admitted on
        // the rounding account and the batch balances in the functional currency.
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "Residue admitted")
                val lines =
                    listOf(
                        foreign(1, usdCash, PostingSide.DEBIT, "1.00", "100.0049"),
                        foreign(2, usdPayable, PostingSide.CREDIT, "1.00", "100.0051"),
                        line(3, rounding, PostingSide.DEBIT, "0.01", null),
                    )
                preparation
                    .replaceLines(context, draft.id, lines, draft.rowVersion)
                    .let { preparation.submit(context, it.id) }
            }

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        assertEquals(1, posted.receipt.journals.size)
    }

    @Test
    fun `a batch line on an inter-branch account is refused by the opening line rules (R5)`() {
        val tenant = provision("opening-r5-inter-branch")
        val interBranch = schema.insertAccount(tenant.organisationId, "1901", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
            .where(GL_ACCOUNT.ID.eq(interBranch))
            .execute()

        val refusal =
            assertFailsWith<ApplicationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "R5")
                    val lines =
                        listOf(
                            line(1, interBranch, PostingSide.DEBIT, "75.00", null),
                            line(2, equity(tenant), PostingSide.CREDIT, "75.00", null),
                        )
                    preparation.replaceLines(context, draft.id, lines, draft.rowVersion)
                }
            }

        assertEquals(PostingErrorCodes.OPENING_LINES_INVALID, refusal.code)
        assertTrue(refusal.safeDetail.contains("account_restricted"), refusal.safeDetail)
    }

    @Test
    fun `a batch line on a realised-FX account is admitted and posts (R5)`() {
        val tenant = provision("opening-r5-realised")
        val realised = schema.insertAccount(tenant.organisationId, "3900", "EXPENSE")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_REALISED")
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
            .where(GL_ACCOUNT.ID.eq(realised))
            .execute()
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "R5 admitted")
                val lines =
                    listOf(
                        line(1, tenant.cashAccountId, PostingSide.DEBIT, "75.00", null),
                        line(2, realised, PostingSide.CREDIT, "75.00", null),
                    )
                preparation
                    .replaceLines(context, draft.id, lines, draft.rowVersion)
                    .let { preparation.submit(context, it.id) }
            }

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        assertLines(
            tenant,
            posted.receipt.journals
                .single()
                .journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "75.00"),
            exact(realised, PostingSide.CREDIT, "75.00"),
        )
        // An opening is not a settlement: the realised-FX proof finds no violation in its journal.
        assertTrue(
            proofs.realisedFx(tenant.organisationId, WHOLE_RANGE_FROM, WHOLE_RANGE_TO).isEmpty(),
            "the realised-FX proof reports nothing for an opening",
        )
    }

    @Test
    fun `a batch whose lines are on a control account is refused without a subledger provider`() {
        val tenant = provision("opening-no-provider")
        val control =
            schema.insertControlAccount(
                tenant.organisationId,
                "2100",
                "LIABILITY",
                ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
            )
        val refusal =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Control")
                    val lines =
                        listOf(
                            line(1, tenant.cashAccountId, PostingSide.DEBIT, "75.00", null),
                            line(2, control, PostingSide.CREDIT, "75.00", null),
                        )
                    preparation
                        .replaceLines(context, draft.id, lines, draft.rowVersion)
                        .let { preparation.submit(context, it.id) }
                }
            }

        assertEquals(PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_UNAVAILABLE, refusal.code)
    }

    @Test
    fun `an approval after a standard journal is refused, and the batch stays pending`() {
        val tenant = provision("opening-after-standard")
        val batch = submitted(tenant, "100")
        postStandardJournal(tenant)

        val refusal =
            assertFailsWith<ConflictException> {
                approve(tenant, tenant.checker, batch.id)
            }

        assertEquals(PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL, refusal.code)
        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batch.id))
    }

    @Test
    fun `a reversal after a standard journal is refused and the batch stays posted`() {
        val tenant = provision("opening-reverse-after-standard")
        val posted = approve(tenant, tenant.checker, submitted(tenant, "100").id)
        postStandardJournal(tenant)
        val administrator = fx.newAdministrator(tenant, "opening-after-admin")

        val refusal =
            assertFailsWith<ConflictException> {
                boundary.execute("opening reverse") {
                    fx.inContext(tenant, administrator) {
                        posting.reverse(context(tenant, administrator), posted.batch.id, "Late")
                    }
                }
            }

        assertEquals(PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL, refusal.code)
        assertEquals(OpeningBatchStatus.POSTED, status(posted.batch.id))
    }

    @Test
    fun `a batch whose journal total the ledger cannot hold is refused at submission`() {
        val tenant = provision("opening-total-submit")
        val second = fx.manualAccount(tenant.organisationId, "1041", "ASSET")
        val other = fx.manualAccount(tenant.organisationId, "3041", "EQUITY")
        val amount = "90000000000000000"
        var draftId: UUID? = null

        val refusal =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Too large")
                    draftId = draft.id
                    val lines =
                        listOf(
                            line(1, tenant.cashAccountId, PostingSide.DEBIT, amount, null),
                            line(2, second, PostingSide.DEBIT, amount, null),
                            line(3, equity(tenant), PostingSide.CREDIT, amount, null),
                            line(4, other, PostingSide.CREDIT, amount, null),
                        )
                    preparation
                        .replaceLines(context, draft.id, lines, draft.rowVersion)
                        .let { preparation.submit(context, it.id) }
                }
            }

        // The ledger would refuse the journal at approval; the maker is told now, while editable.
        assertEquals(PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE, refusal.code)
        assertEquals(OpeningBatchStatus.DRAFT, status(checkNotNull(draftId)))
        assertEquals(0, journalCount(tenant))
    }

    @Test
    fun `a batch dated where no fiscal period covers it is refused at submission`() {
        val tenant = provision("opening-no-period-submit")
        val fiscalYearBefore = LocalDate.of(1999, 1, 1)
        var draftId: UUID? = null

        val refusal =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, fiscalYearBefore, "No period")
                    draftId = draft.id
                    val lines =
                        listOf(
                            line(1, tenant.cashAccountId, PostingSide.DEBIT, "5", null),
                            line(2, equity(tenant), PostingSide.CREDIT, "5", null),
                        )
                    preparation
                        .replaceLines(context, draft.id, lines, draft.rowVersion)
                        .let { preparation.submit(context, it.id) }
                }
            }

        assertEquals(PostingErrorCodes.PERIOD_NOT_FOUND, refusal.code)
        assertEquals(OpeningBatchStatus.DRAFT, status(checkNotNull(draftId)))
    }

    @Test
    fun `a batch whose branch is suspended after submission is refused at approval`() {
        val tenant = provision("opening-branch-suspended")
        val branch = schema.insertBranch(tenant.organisationId, "BRS")
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "Suspended")
                val lines =
                    listOf(
                        line(1, tenant.cashAccountId, PostingSide.DEBIT, "75", branch),
                        line(2, equity(tenant), PostingSide.CREDIT, "75", branch),
                    )
                preparation
                    .replaceLines(context, draft.id, lines, draft.rowVersion)
                    .let { preparation.submit(context, it.id) }
            }
        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "SUSPENDED")
            .where(BRANCH.ID.eq(branch))
            .execute()

        val refusal =
            assertFailsWith<ConflictException> { approve(tenant, tenant.checker, batch.id) }

        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, refusal.code)
        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batch.id))
        assertEquals(0, journalCount(tenant))
    }

    @Test
    fun `a batch line on an FX_REVALUATION account is admitted and posts (R5)`() {
        val tenant = provision("opening-r5-revaluation")
        val revaluation = schema.insertAccount(tenant.organisationId, "3950", "EXPENSE")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_REVALUATION")
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
            .where(GL_ACCOUNT.ID.eq(revaluation))
            .execute()
        val batch =
            fx.inContext(tenant, tenant.maker) {
                val context = context(tenant)
                val draft = preparation.create(context, null, "R5 revaluation")
                val lines =
                    listOf(
                        line(1, tenant.cashAccountId, PostingSide.DEBIT, "75.00", null),
                        line(2, revaluation, PostingSide.CREDIT, "75.00", null),
                    )
                preparation
                    .replaceLines(context, draft.id, lines, draft.rowVersion)
                    .let { preparation.submit(context, it.id) }
            }

        val posted = approve(tenant, tenant.checker, batch.id)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        assertLines(
            tenant,
            posted.receipt.journalEntryId,
            exact(tenant.cashAccountId, PostingSide.DEBIT, "75.00"),
            exact(revaluation, PostingSide.CREDIT, "75.00"),
        )
    }

    @Test
    fun `a rate with more integer digits than the ledger holds is refused by row`() {
        val tenant = provision("opening-rate-overflow")
        val usd = fx.manualAccount(tenant.organisationId, "1036", "ASSET", "USD")

        val refusal =
            assertFailsWith<ApplicationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Rate")
                    val lines =
                        listOf(
                            foreign(1, usd, PostingSide.DEBIT, "1.00", "99999999999"),
                            line(2, equity(tenant), PostingSide.CREDIT, "1.00", null),
                        )
                    preparation.replaceLines(context, draft.id, lines, draft.rowVersion)
                }
            }

        assertEquals(PostingErrorCodes.OPENING_LINES_INVALID, refusal.code)
        assertTrue(refusal.safeDetail.contains("Row 1: rate_invalid."), refusal.safeDetail)
    }

    @Test
    fun `a line whose functional amount exceeds the ledger is refused by row`() {
        val tenant = provision("opening-functional-overflow")
        val usd = fx.manualAccount(tenant.organisationId, "1037", "ASSET", "USD")

        val refusal =
            assertFailsWith<ApplicationException> {
                fx.inContext(tenant, tenant.maker) {
                    val context = context(tenant)
                    val draft = preparation.create(context, null, "Functional")
                    // 10^16 at 1000 is 10^19 functional: twenty integer digits, where the ledger
                    // holds seventeen. Each input is valid on its own.
                    val lines =
                        listOf(
                            foreign(1, usd, PostingSide.DEBIT, "10000000000000000", "1000"),
                            line(2, equity(tenant), PostingSide.CREDIT, "1.00", null),
                        )
                    preparation.replaceLines(context, draft.id, lines, draft.rowVersion)
                }
            }

        assertEquals(PostingErrorCodes.OPENING_LINES_INVALID, refusal.code)
        assertTrue(refusal.safeDetail.contains("Row 1: amount_invalid."), refusal.safeDetail)
    }

    @Test
    fun `a CSV rate with more integer digits than the ledger holds is refused by row`() {
        val tenant = provision("opening-csv-rate-overflow")
        fx.manualAccount(tenant.organisationId, "1038", "ASSET", "USD")

        val refusal =
            assertFailsWith<ApplicationException> {
                importCsv(tenant, "1038,,USD,DEBIT,1.00,99999999999,")
            }

        assertEquals(PostingErrorCodes.OPENING_IMPORT_INVALID, refusal.code)
        assertTrue(refusal.safeDetail.contains("Row 2: rate_invalid."), refusal.safeDetail)
    }

    @Test
    fun `a CSV functional amount that exceeds the ledger is refused by row`() {
        val tenant = provision("opening-csv-functional-overflow")
        fx.manualAccount(tenant.organisationId, "1039", "ASSET", "USD")

        val refusal =
            assertFailsWith<ApplicationException> {
                importCsv(tenant, "1039,,USD,DEBIT,10000000000000000,1000,")
            }

        assertEquals(PostingErrorCodes.OPENING_IMPORT_INVALID, refusal.code)
        assertTrue(refusal.safeDetail.contains("Row 2: amount_invalid."), refusal.safeDetail)
    }

    /**
     * A standard journal commits first and an opening approval queues behind it on the
     * tenant's journal counter. Under `SERIALIZABLE` the approval must not post after the standard
     * journal: it is refused with `opening_after_first_journal`, and the batch stays pending (I5).
     * The counter is held, both acts are queued on it, and the holder releases it, so the first
     * queued act commits first.
     */
    @Test
    fun `a standard journal that commits first refuses a racing approval of the opening`() {
        val tenant = provision("opening-race-approve")
        val batch = submitted(tenant, "100")
        val standard = standardDraft(tenant)

        val (standardOutcome, openingOutcome) =
            queuedOnCounter(
                tenant,
                first = {
                    fx.inContext(tenant, tenant.checker) {
                        manual.approve(
                            ManualJournalTransitionCommand(
                                fx.context(tenant, tenant.checker),
                                standard,
                            ),
                        )
                    }
                },
                second = { approve(tenant, tenant.checker, batch.id) },
            )

        assertTrue(standardOutcome.isSuccess, "the standard journal queued first posts")
        val refusal = assertIs<ConflictException>(openingOutcome.exceptionOrNull())
        assertEquals(PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL, refusal.code)
        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batch.id))
        assertEquals(1, journalCount(tenant), "the standard journal alone")
    }

    @Test
    fun `a standard journal that commits first refuses a racing reversal of the opening`() {
        val tenant = provision("opening-race-reverse")
        val posted = approve(tenant, tenant.checker, submitted(tenant, "100").id)
        val administrator = fx.newAdministrator(tenant, "opening-race-admin")
        val standard = standardDraft(tenant)

        val (standardOutcome, reversalOutcome) =
            queuedOnCounter(
                tenant,
                first = {
                    fx.inContext(tenant, tenant.checker) {
                        manual.approve(
                            ManualJournalTransitionCommand(
                                fx.context(tenant, tenant.checker),
                                standard,
                            ),
                        )
                    }
                },
                second = {
                    boundary.execute("opening reverse") {
                        fx.inContext(tenant, administrator) {
                            posting.reverse(context(tenant, administrator), posted.batch.id, "Late")
                        }
                    }
                },
            )

        assertTrue(standardOutcome.isSuccess, "the standard journal queued first posts")
        val refusal = assertIs<ConflictException>(reversalOutcome.exceptionOrNull())
        assertEquals(PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL, refusal.code)
        assertEquals(OpeningBatchStatus.POSTED, status(posted.batch.id))
        assertEquals(2, journalCount(tenant), "the opening and the standard journal, no mirror")
    }

    /** A standard manual journal drafted and submitted by the maker, ready for the checker. */
    private fun standardDraft(tenant: ManualJournalFixture.Tenant): UUID {
        val draft = fx.create(tenant, tenant.maker, "75.00").id
        fx.submit(tenant, tenant.maker, draft)
        return draft
    }

    /** The outcomes of two acts, each queued on the tenant's journal counter behind a holder. */
    private fun <A : Any, B : Any> queuedOnCounter(
        tenant: ManualJournalFixture.Tenant,
        first: () -> A,
        second: () -> B,
    ): Pair<Result<A>, Result<B>> {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder =
            Thread {
                dsl.transaction { config ->
                    DSL
                        .using(config)
                        .fetch(
                            "select 1 from reference_sequence where organisation_id = ? for update",
                            tenant.organisationId,
                        )
                    held.countDown()
                    release.await()
                }
            }
        holder.start()
        check(held.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the holder took the counter" }
        val firstOutcome = AtomicReference<Result<A>>()
        val secondOutcome = AtomicReference<Result<B>>()
        val firstAct = Thread { firstOutcome.set(runCatching(first)) }
        firstAct.start()
        awaitWaitersOnCounter(1)
        val secondAct = Thread { secondOutcome.set(runCatching(second)) }
        secondAct.start()
        awaitWaitersOnCounter(2)
        release.countDown()
        holder.join()
        firstAct.join()
        secondAct.join()
        return checkNotNull(firstOutcome.get()) to checkNotNull(secondOutcome.get())
    }

    /** Waits until [count] sessions of this database are queued on the journal counter. */
    private fun awaitWaitersOnCounter(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (waitersOnCounter() < count) {
            check(System.nanoTime() < deadline) { "$count acts never queued on the counter" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun waitersOnCounter(): Int =
        (
            dsl.fetchValue(
                "select count(*) from pg_stat_activity where datname = current_database() " +
                    "and wait_event_type = 'Lock' and query ilike '%reference_sequence%'",
            ) as Number
        ).toInt()

    /** Imports [csv] as a draft's lines, through the import route the maker uses. */
    private fun importCsv(
        tenant: ManualJournalFixture.Tenant,
        row: String,
    ) {
        fx.inContext(tenant, tenant.maker) {
            val context = context(tenant)
            val draft = preparation.create(context, null, "CSV")
            val csv = "$CSV_HEADER\n$row\n"
            preparation.importCsv(context, draft.id, csv, draft.rowVersion)
        }
    }

    /** The stored line of a journal, as the ledger holds it, in a comparable form. */
    private data class PostedLine(
        val accountId: UUID,
        val side: PostingSide,
        val amount: BigDecimal,
        val functionalAmount: BigDecimal,
        val exchangeRate: BigDecimal,
    )

    /** An expected line; amounts compare by value, so a trailing zero is not a difference. */
    private fun exact(
        accountId: UUID,
        side: PostingSide,
        amount: String,
        functional: String = amount,
        rate: String = "1",
    ) = PostedLine(
        accountId = accountId,
        side = side,
        amount = BigDecimal(amount).stripTrailingZeros(),
        functionalAmount = BigDecimal(functional).stripTrailingZeros(),
        exchangeRate = BigDecimal(rate).stripTrailingZeros(),
    )

    /** The lines of one journal are exactly [expected]: no more, no fewer, in no order. */
    private fun assertLines(
        tenant: ManualJournalFixture.Tenant,
        journalEntryId: UUID,
        vararg expected: PostedLine,
    ) {
        val actual =
            ledger
                .findJournalLinesForEntries(tenant.organisationId, listOf(journalEntryId))
                .getValue(journalEntryId)
                .map {
                    PostedLine(
                        accountId = it.accountId,
                        side = it.side,
                        amount = it.amount.stripTrailingZeros(),
                        functionalAmount = it.functionalAmount.stripTrailingZeros(),
                        exchangeRate = it.exchangeRate.stripTrailingZeros(),
                    )
                }
        val order = compareBy<PostedLine>({ it.accountId.toString() }, { it.side.name })
        assertEquals(expected.toList().sortedWith(order), actual.sortedWith(order))
    }

    /** Across [journalEntryIds], every account of every branch nets to zero. */
    private fun assertNetsToZero(
        tenant: ManualJournalFixture.Tenant,
        journalEntryIds: List<UUID>,
    ) {
        val lines = ledger.findJournalLinesForEntries(tenant.organisationId, journalEntryIds)
        val net = HashMap<UUID, BigDecimal>()
        lines.values.flatten().forEach { line ->
            val signed =
                if (line.side == PostingSide.DEBIT) {
                    line.functionalAmount
                } else {
                    -line.functionalAmount
                }
            net.merge(line.accountId, signed, BigDecimal::add)
        }
        assertTrue(
            net.values.all { it.signum() == 0 },
            "every account nets to zero across the batch and its reversal: $net",
        )
    }

    /** The tenant's ACTIVE `INTER_BRANCH` account, which a batch spanning branches needs (B2). */
    private fun interBranchAccount(tenant: ManualJournalFixture.Tenant): UUID {
        val account = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
        return account
    }

    /** An INCOME account designated `FX_ROUNDING`, the one account a residue may sit on. */
    private fun fxRoundingAccount(tenant: ManualJournalFixture.Tenant): UUID {
        val account = schema.insertAccount(tenant.organisationId, "4900", "INCOME")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_ROUNDING")
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, true)
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
        return account
    }

    /** A balanced cash and equity pair on [branchId], of [amount] each side. */
    private fun branchPair(
        tenant: ManualJournalFixture.Tenant,
        branchId: UUID,
        amount: String,
        first: Int,
    ): List<OpeningLineInput> =
        listOf(
            line(first, tenant.cashAccountId, PostingSide.DEBIT, amount, branchId),
            line(first + 1, equity(tenant), PostingSide.CREDIT, amount, branchId),
        )

    private fun foreign(
        number: Int,
        accountId: UUID,
        side: PostingSide,
        amount: String,
        rate: String,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = accountId,
        branchId = null,
        branchUnresolved = false,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = "USD",
        exchangeRate = BigDecimal(rate),
        subledgerItemCount = null,
    )

    /** A standard (non-opening) manual journal, created, submitted and approved. */
    private fun postStandardJournal(tenant: ManualJournalFixture.Tenant) {
        val draft = fx.create(tenant, tenant.maker, "75.00").id
        fx.submit(tenant, tenant.maker, draft)
        fx.inContext(tenant, tenant.checker) {
            manual.approve(
                ManualJournalTransitionCommand(fx.context(tenant, tenant.checker), draft),
            )
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun provision(label: String): ManualJournalFixture.Tenant {
        val tenant = fx.provisionTenant(label)
        equityByOrganisation[tenant.organisationId] =
            fx.manualAccount(tenant.organisationId, "3010", "EQUITY")
        for (actor in listOf(tenant.maker, tenant.checker)) {
            fx.grantDirectly(
                tenant.organisationId,
                actor,
                AccountingPermissions.OPENING_BALANCE_PREPARE,
            )
            fx.grantDirectly(
                tenant.organisationId,
                actor,
                AccountingPermissions.OPENING_BALANCE_APPROVE,
            )
        }
        return tenant
    }

    /** A balanced batch of [amount] in cash and equity, submitted by the maker. */
    private fun submitted(
        tenant: ManualJournalFixture.Tenant,
        amount: String,
    ) = fx.inContext(tenant, tenant.maker) {
        val draft = preparation.create(context(tenant), null, "Migration")
        val withLines =
            preparation.replaceLines(
                context(tenant),
                draft.id,
                listOf(
                    line(1, tenant.cashAccountId, PostingSide.DEBIT, amount, null),
                    line(2, equity(tenant), PostingSide.CREDIT, amount, null),
                ),
                draft.rowVersion,
            )
        preparation.submit(context(tenant), withLines.id)
    }

    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        batchId: UUID,
    ) = boundary.execute("opening approve") {
        fx.inContext(tenant, actor) {
            posting.approve(context(tenant, actor), batchId, reason = null)
        }
    }

    private fun status(batchId: UUID): OpeningBatchStatus {
        val value =
            dsl
                .select(OPENING_BALANCE_BATCH.STATUS)
                .from(OPENING_BALANCE_BATCH)
                .where(OPENING_BALANCE_BATCH.ID.eq(batchId))
                .fetchOne(OPENING_BALANCE_BATCH.STATUS)
        return OpeningBatchStatus.valueOf(checkNotNull(value) { "the batch exists" })
    }

    private fun journalCount(tenant: ManualJournalFixture.Tenant): Int = fx.journalCount(tenant)

    private fun auditCount(
        tenant: ManualJournalFixture.Tenant,
        action: String,
        outcome: String? = null,
    ): Int {
        val condition =
            AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId).and(AUDIT_EVENT.ACTION.eq(action))
        return dsl.fetchCount(
            AUDIT_EVENT,
            outcome?.let { condition.and(AUDIT_EVENT.OUTCOME.eq(it)) } ?: condition,
        )
    }

    private fun equity(tenant: ManualJournalFixture.Tenant): UUID =
        checkNotNull(equityByOrganisation[tenant.organisationId]) { "provision the tenant first" }

    private fun context(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID = tenant.maker,
    ): AccountingContext = AccountingContext(tenant.organisationId, null, actor)

    private companion object {
        val WHOLE_RANGE_FROM: LocalDate = LocalDate.of(1900, 1, 1)
        val WHOLE_RANGE_TO: LocalDate = LocalDate.of(9999, 12, 31)
        const val WAIT_SECONDS = 30L
        const val POLL_MILLIS = 50L
        const val CSV_HEADER =
            "account_code,branch_code,currency,direction,amount,exchange_rate,subledger_item_count"
    }

    private fun line(
        number: Int,
        accountId: UUID,
        side: PostingSide,
        amount: String,
        branchId: UUID?,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = accountId,
        branchId = branchId,
        branchUnresolved = false,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = "KES",
        exchangeRate = null,
        subledgerItemCount = null,
    )
}
