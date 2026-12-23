package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The inter-branch cases of #519 that need the production engine on PostgreSQL: a foreign leg and
 * a rounding residue in a branch, the realised line of a settlement in a branch, refusals of a
 * suspended counterpart, another tenant's branch and a non-allowed entry type, and two requests
 * crossing the same pair of branches in opposite directions.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterBranchCasesIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
    private val engine: PostingEngine,
    private val postingTransactions: PostingTransactionBoundary,
    jdbcTemplate: JdbcTemplate,
) {
    private val posting =
        PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)
    private val schema = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `a foreign-currency leg in a counterpart branch keeps its own amount and rate there`() {
        val tenant = posting.provisionTenant("ib-foreign-counterpart")
        val branchB = schema.insertBranch(tenant.organisationId, "B-f")
        val inter = interBranchAccount(tenant)
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")

        val receipt =
            post(
                tenant,
                "ib-foreign",
                tenant.branchId,
                listOf(
                    leg(tenant.creditAccountId, PostingSide.CREDIT, "52800.00", KES),
                    foreign(usd, PostingSide.DEBIT, "400.00", "132", "52800.00").onBranch(branchB),
                ),
            )

        val counterpart = journalOf(receipt, branchB).journalEntryId
        val foreignLine = lineOf(counterpart, usd)
        assertEquals(0, BigDecimal("400").compareTo(foreignLine.amount), "its own amount")
        assertEquals(0, BigDecimal("52800").compareTo(foreignLine.functionalAmount))
        assertEquals(0, BigDecimal("132").compareTo(foreignLine.exchangeRate))
        assertEquals("KES", headerOf(counterpart).currencyCode, "mixed, so functional")
        val balancing = lineOf(counterpart, inter)
        assertEquals("CREDIT", balancing.direction, "B's debit is balanced on INTER_BRANCH")
        assertEquals(0, BigDecimal("52800").compareTo(balancing.functionalAmount))
        assertBalanced(counterpart)
    }

    @Test
    fun `a rounding residue of a cross-branch posting goes to the origin, not a counterpart`() {
        val tenant = posting.provisionTenant("ib-rounding")
        val branchB = schema.insertBranch(tenant.organisationId, "B-r")
        interBranchAccount(tenant)
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val jpy = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "JPY")
        val fxRounding =
            chart.insertAccount(
                tenant.organisationId,
                "4900",
                accountClass = "EXPENSE",
                manualPostingAllowed = true,
                designation = "FX_ROUNDING",
            )

        // The worked residue of PostingLegsConversionTests: USD 1.00 at 1.0849 is 1.08, JPY 1 at
        // 1.0851 is 1.09, the difference under half a minor unit, so it is the rounding line's.
        val receipt =
            post(
                tenant,
                "ib-rounding",
                tenant.branchId,
                listOf(
                    leg(jpy, PostingSide.CREDIT, "1", JPY, "1.0851", "1.09"),
                    leg(fxRounding, PostingSide.DEBIT, "0.01", KES),
                    foreign(usd, PostingSide.DEBIT, "1.00", "1.0849", "1.08").onBranch(branchB),
                ),
            )

        val origin = journalOf(receipt, tenant.branchId).journalEntryId
        val rounding = lineOf(origin, fxRounding)
        assertEquals("DEBIT", rounding.direction)
        assertEquals(0, BigDecimal("0.01").compareTo(rounding.functionalAmount))
        val counterpart = journalOf(receipt, branchB).journalEntryId
        assertEquals(0L, countLines(counterpart, fxRounding), "no rounding in the counterpart")
        assertBalanced(origin)
        assertBalanced(counterpart)
    }

    @Test
    fun `a settlement in a counterpart branch restates from it and books its realised line`() {
        val tenant = posting.provisionTenant("ib-settle")
        val branchB = schema.insertBranch(tenant.organisationId, "B-s")
        interBranchAccount(tenant)
        val realised = realisedAccount(tenant)
        val usd =
            schema.insertAccount(
                tenant.organisationId,
                "1020",
                "ASSET",
                "USD",
                isMonetary = true,
            )
        // The position lives in B: USD 1000 booked at 129.5 there, nowhere else.
        book(tenant, branchB, usd, "book-s")

        val receipt =
            post(
                tenant,
                "ib-settle",
                tenant.branchId,
                listOf(
                    leg(tenant.debitAccountId, PostingSide.DEBIT, "52800.00", KES),
                    settlement(usd, branchB),
                ),
            )

        val counterpart = journalOf(receipt, branchB).journalEntryId
        val receivable = lineOf(counterpart, usd)
        assertEquals(0, BigDecimal("51800").compareTo(receivable.functionalAmount), "carried at B")
        assertEquals(0, BigDecimal("52800").compareTo(receivable.marketFunctionalAmount))
        val gain = lineOf(counterpart, realised)
        assertEquals("CREDIT", gain.direction)
        assertEquals(0, BigDecimal("1000").compareTo(gain.functionalAmount), "|M - C|")
        assertNull(gain.marketFunctionalAmount)
        assertBalanced(counterpart)
    }

    @Test
    fun `the realised-FX and inter-branch proofs pass a counterpart settlement`() {
        val tenant = posting.provisionTenant("ib-settle-proof")
        val branchB = schema.insertBranch(tenant.organisationId, "B-sp")
        interBranchAccount(tenant)
        realisedAccount(tenant)
        val usd =
            schema.insertAccount(
                tenant.organisationId,
                "1020",
                "ASSET",
                "USD",
                isMonetary = true,
            )
        book(tenant, branchB, usd, "book-sp")
        post(
            tenant,
            "ib-settle-proof",
            tenant.branchId,
            listOf(
                leg(tenant.debitAccountId, PostingSide.DEBIT, "52800.00", KES),
                settlement(usd, branchB),
            ),
        )

        // B's restated line and its realised line are balanced inside B by INTER_BRANCH, so the
        // realised proof reads B's journal as sound and the inter-branch request nets to zero.
        val day = tenant.businessDate
        assertTrue(proofs.realisedFx(tenant.organisationId, day, day).isEmpty(), "realised")
        assertTrue(proofs.interBranch(tenant.organisationId, day, day).isEmpty(), "inter-branch")
    }

    @Test
    fun `two settlements of one account in two counterpart branches are admitted, one line each`() {
        val tenant = posting.provisionTenant("ib-settle-two")
        val branchB = schema.insertBranch(tenant.organisationId, "B-t")
        val branchC = schema.insertBranch(tenant.organisationId, "C-t")
        interBranchAccount(tenant)
        val realised = realisedAccount(tenant)
        val usd =
            schema.insertAccount(
                tenant.organisationId,
                "1020",
                "ASSET",
                "USD",
                isMonetary = true,
            )
        book(tenant, branchB, usd, "book-two-b")
        book(tenant, branchC, usd, "book-two-c")

        val receipt =
            post(
                tenant,
                "ib-settle-two",
                tenant.branchId,
                listOf(
                    leg(tenant.debitAccountId, PostingSide.DEBIT, "105600.00", KES),
                    settlement(usd, branchB),
                    settlement(usd, branchC),
                ),
            )

        assertEquals(3, receipt.journals.size, "the origin and two counterparts")
        for (branch in listOf(branchB, branchC)) {
            val journal = journalOf(receipt, branch).journalEntryId
            assertEquals(0, BigDecimal("51800").compareTo(lineOf(journal, usd).functionalAmount))
            val gain = lineOf(journal, realised).functionalAmount
            assertEquals(0, BigDecimal("1000").compareTo(gain))
            assertBalanced(journal)
        }
    }

    @Test
    fun `a suspended counterpart branch refuses the posting and writes nothing`() {
        val tenant = posting.provisionTenant("ib-suspended")
        val branchB = schema.insertBranch(tenant.organisationId, "B-x")
        interBranchAccount(tenant)
        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "SUSPENDED")
            .where(BRANCH.ID.eq(branchB))
            .execute()
        val before = requestCount(tenant)

        val error =
            assertFailsWith<ConflictException> {
                post(tenant, "ib-suspended", tenant.branchId, crossLegs(tenant, branchB))
            }

        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, error.code)
        assertEquals(before, requestCount(tenant), "no claim was written")
    }

    @Test
    fun `another tenant's branch named as a counterpart is refused and writes nothing`() {
        val tenant = posting.provisionTenant("ib-foreign-tenant")
        val other = posting.provisionTenant("ib-other-tenant")
        interBranchAccount(tenant)
        val before = requestCount(tenant)

        val error =
            assertFailsWith<ConflictException> {
                post(tenant, "ib-other-tenant", tenant.branchId, crossLegs(tenant, other.branchId))
            }

        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, error.code)
        assertEquals(before, requestCount(tenant), "no claim was written")
    }

    @Test
    fun `a manual entry across branches is refused and writes nothing`() {
        val tenant = posting.provisionTenant("ib-manual")
        val branchB = schema.insertBranch(tenant.organisationId, "B-m")
        interBranchAccount(tenant)
        val before = requestCount(tenant)

        val error =
            assertFailsWith<InvalidOperationException> {
                post(
                    tenant,
                    "ib-manual",
                    tenant.branchId,
                    crossLegs(tenant, branchB),
                    JournalEntryType.MANUAL,
                )
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ENTRY_TYPE_NOT_SUPPORTED, error.code)
        assertEquals(before, requestCount(tenant), "no claim was written")
    }

    @Test
    fun `opposite crossings of one branch pair, run on real threads, both commit`() {
        val tenant = posting.provisionTenant("ib-concurrent")
        val branchB = schema.insertBranch(tenant.organisationId, "B-c")
        interBranchAccount(tenant)
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // Head office to B, and B to head office: each takes the other as its counterpart, so
            // the two postings lock the same two branches in opposite directions.
            val towards =
                pool.submit<Outcome> {
                    barrier.await()
                    attempt { post(tenant, "ib-ab", tenant.branchId, crossLegs(tenant, branchB)) }
                }
            val back =
                pool.submit<Outcome> {
                    barrier.await()
                    attempt { post(tenant, "ib-ba", branchB, crossLegs(tenant, tenant.branchId)) }
                }
            val outcomes =
                listOf(towards.get(120, TimeUnit.SECONDS), back.get(120, TimeUnit.SECONDS))

            // The branch locks are FOR SHARE, so the two postings do not wait on each other there.
            // They do share the account rows and the journal counter, so a serialization conflict
            // between them is possible, and the posting transaction retries it: both commit. The
            // order in which the branches are locked is asserted by the unit test
            // (`InterBranchLockOrderTests`), because a concurrent run cannot observe it.
            outcomes.forEach { outcome ->
                assertTrue(outcome is Outcome.Committed, "both postings commit: $outcome")
            }
            outcomes.filterIsInstance<Outcome.Committed>().forEach { outcome ->
                outcome.receipt.journals.forEach { assertBalanced(it.journalEntryId) }
            }
            assertEquals(0, netInterBranch(tenant).signum(), "INTER_BRANCH nets to zero")
        } finally {
            pool.shutdownNow()
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    private sealed interface Outcome {
        data class Committed(
            val receipt: PostingReceipt,
        ) : Outcome

        data class Refused(
            val error: Throwable,
        ) : Outcome
    }

    private fun attempt(block: () -> PostingReceipt): Outcome =
        try {
            Outcome.Committed(block())
        } catch (error: Throwable) {
            Outcome.Refused(error)
        }

    /** The tenant's INTER_BRANCH account: an ordinary KES asset. */
    private fun interBranchAccount(tenant: Tenant): UUID =
        chart.insertAccount(
            tenant.organisationId,
            "1900",
            accountClass = "ASSET",
            designation = "INTER_BRANCH",
        )

    /** The tenant's FX_REALISED account: an income account, postable, never manual. */
    private fun realisedAccount(tenant: Tenant): UUID =
        chart.insertAccount(
            tenant.organisationId,
            "4990",
            accountClass = "INCOME",
            designation = "FX_REALISED",
        )

    /** A single-branch opening position in [branch]: USD 1000 at 129.5, funded from liability. */
    private fun book(
        tenant: Tenant,
        branch: UUID,
        usd: UUID,
        reference: String,
    ) {
        post(
            tenant,
            reference,
            branch,
            listOf(
                foreign(usd, PostingSide.DEBIT, "1000.00", "129.5", "129500.00"),
                leg(tenant.creditAccountId, PostingSide.CREDIT, "129500.00", KES),
            ),
        )
    }

    /** A flagged USD 400 credit at 132 in [branch]: a collection, carried at the booking rate. */
    private fun settlement(
        usd: UUID,
        branch: UUID,
    ): PostingLeg =
        foreign(usd, PostingSide.CREDIT, "400.00", "132", "52800.00")
            .copy(settlesAtCarrying = true, marketFunctionalAmount = BigDecimal("52800.00"))
            .onBranch(branch)

    /** Origin debits 500 KES; the counterpart [branch] credits 500 KES. */
    private fun crossLegs(
        tenant: Tenant,
        branch: UUID,
    ) = listOf(
        leg(tenant.debitAccountId, PostingSide.DEBIT, "500.00", KES),
        leg(tenant.creditAccountId, PostingSide.CREDIT, "500.00", KES).onBranch(branch),
    )

    /**
     * Posts one request through the engine in its own posting transaction, from [origin]. Its
     * counterparts are the branches its legs name other than the origin, so the request names them
     * before its claim, as a caller does. Each fact carries the amount of its branch's first leg.
     */
    private fun post(
        tenant: Tenant,
        reference: String,
        origin: UUID,
        legs: List<PostingLeg>,
        entryType: JournalEntryType = JournalEntryType.STANDARD,
    ): PostingReceipt {
        val counterparts = legs.mapNotNull { it.branchId }.filter { it != origin }.distinct()
        val facts =
            listOf(FinancialFact("AMOUNT", legs.first { it.branchId == null }.amount)) +
                counterparts.map { branch ->
                    FinancialFact(
                        "AMOUNT",
                        legs.first { it.branchId == branch }.amount,
                        branchId = branch,
                    )
                }
        val request =
            LedgerPostingRequest(
                context = AccountingContext(tenant.organisationId, origin, ACTOR),
                source = posting.source(reference),
                eventCode = "SAVINGS_DEPOSIT",
                entryType = entryType,
                narrative = "Inter-branch case",
                dates = PostingDateRequest(),
                financialFacts = facts,
            )
        return inContext(tenant, origin) {
            postingTransactions.execute("inter-branch case") {
                engine.post(request) { ResolvedLegs(legs, null) }
            }
        }
    }

    /**
     * Installs the ambient request context the engine reconciles the caller's claim against, with
     * the origin as its branch: a posting from branch B runs in B's request, as a caller would.
     */
    private fun <T> inContext(
        tenant: Tenant,
        origin: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(tenant.organisationId),
                branch = BranchContext(origin),
                actor = ActorContext(ACTOR, null, null, null),
                correlation = null,
            ),
        ) {
            withRequestContext(block)
        }

    /** A KES or other leg at par, with no rate and no branch. */
    @Suppress("LongParameterList")
    // A leg names every field the engine reads; splitting the constructor hides what a test sets.
    private fun leg(
        account: UUID,
        side: PostingSide,
        amount: String,
        currency: String,
        rate: String? = null,
        functional: String? = null,
    ) = PostingLeg(
        accountId = account,
        side = side,
        amount = MonetaryAmount(BigDecimal(amount), currency),
        functionalPerUnitRate = rate?.let(::BigDecimal),
        functionalAmount = functional?.let(::BigDecimal),
    )

    /** A USD leg declaring its [rate] and its functional amount. */
    private fun foreign(
        account: UUID,
        side: PostingSide,
        amount: String,
        rate: String,
        functional: String,
    ): PostingLeg = leg(account, side, amount, USD, rate, functional)

    private fun PostingLeg.onBranch(branch: UUID): PostingLeg = copy(branchId = branch)

    private fun journalOf(
        receipt: PostingReceipt,
        branch: UUID,
    ) = receipt.journals.single { it.branchId == branch }

    private fun lineOf(
        journalEntryId: UUID,
        account: UUID,
    ) = dsl
        .selectFrom(JOURNAL_LINE)
        .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
        .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
        .fetchSingle()

    private fun countLines(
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

    private fun headerOf(journalEntryId: UUID) =
        dsl.selectFrom(JOURNAL_ENTRY).where(JOURNAL_ENTRY.ID.eq(journalEntryId)).fetchSingle()

    /** A journal's header agrees with its lines: both totals equal, and the lines balance. */
    private fun assertBalanced(journalEntryId: UUID) {
        val header = headerOf(journalEntryId)
        val debit = header.totalDebitFunctional ?: BigDecimal.ZERO
        val credit = header.totalCreditFunctional ?: BigDecimal.ZERO
        assertEquals(0, debit.compareTo(credit), "the header's totals agree")
        val sum =
            dsl
                .select(DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT))
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
                .fetchSingle()
                .value1()
        assertEquals(0, (sum ?: BigDecimal.ZERO).signum(), "the lines of a journal balance")
    }

    private fun requestCount(tenant: Tenant): Int =
        dsl.fetchCount(POSTING_REQUEST, POSTING_REQUEST.ORGANISATION_ID.eq(tenant.organisationId))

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

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val KES = "KES"
        const val USD = "USD"
        const val JPY = "JPY"
    }
}
