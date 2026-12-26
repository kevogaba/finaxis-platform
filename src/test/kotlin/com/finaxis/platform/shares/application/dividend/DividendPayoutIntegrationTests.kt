package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.DividendFixture.Companion.YEAR_END
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.DividendPayout
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.account.ShareAccountErrors
import com.finaxis.platform.shares.application.account.ShareMovementService
import com.finaxis.platform.shares.application.query.DividendQueryService
import com.finaxis.platform.shares.application.query.DividendTotalsQueryService
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A posted dividend paid out on PostgreSQL (#564, ADR 0064 S9, S21): each route, what stays payable
 * to the member and why, and that nothing is paid twice.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Every bean the payout is built from, and the acts before it.
class DividendPayoutIntegrationTests(
    private val dsl: DSLContext,
    private val dividends: DividendDeclarationService,
    private val approvals: DividendApprovalService,
    private val reversals: DividendReversalService,
    private val payouts: DividendPayoutService,
    private val routes: DividendRouteService,
    private val reads: DividendQueryService,
    private val totals: DividendTotalsQueryService,
    private val boundary: PostingTransactionBoundary,
    private val transactions: PostingTransactions,
    private val transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
    private val context: ApplicationContext,
) {
    private val fixture = DividendFixture(context, dsl, database)
    private val untaxed = PackFlags(dividendNeedsRegulator = false, dividendTax = "0")

    @Test
    fun `a member's choice comes before the by-laws' default and what buys shares grows them`() {
        val society = fixture.society(bylaws = reinvested)
        val default = fixture.holder(society, "M-1", YEAR_END to "1000")
        val chosen = fixture.holder(society, "M-2", YEAR_END to "500")
        society.choose(chosen, DividendPayoutRoute.PAYABLE)
        val (declaration, checker) = society.posted("8")

        payouts.request(checker, declaration)
        fixture.payOut(society, declaration, checker.actorId)

        assertEquals(
            mapOf(default to "REINVEST", chosen to null),
            routed(society, declaration),
        )
        assertEquals("1080", held(default))
        assertEquals("500", held(chosen))
        assertEquals("80", moved(society, AccountRole.MEMBER_PAYABLE, "DEBIT"))
        val bought = movements(default).single { it.first == "REINVESTMENT" }
        assertEquals("80", bought.second)
        assertEquals(1, audited(declaration, "dividend.pay_out"))
        // Any member paid out makes the dividend final (S21).
        refused(DividendErrors.NOT_REVERSIBLE) {
            boundary.execute("dividend reversal test") {
                reversals.reverse(society.checker(), declaration, "Wrong rate")
            }
        }
    }

    @Test
    fun `with no by-law a dividend stays payable and is listed until the member chooses`() {
        val society = fixture.society()
        val account = fixture.holder(society, "M-1", YEAR_END to "1000")
        val (declaration, checker) = society.posted("8")

        fixture.payOut(society, declaration, checker.actorId)
        val kept = page(society, declaration, DividendPayoutRoute.PAYABLE)
        assertEquals(listOf(account), kept.map { it.shareAccountId })
        assertNull(kept.single().payoutRoute)
        assertTrue(page(society, declaration, DividendPayoutRoute.REINVEST).isEmpty())

        society.choose(account, DividendPayoutRoute.REINVEST)
        payouts.request(checker, declaration)
        fixture.payOut(society, declaration, checker.actorId)
        assertEquals("1080", held(account))
        refused(DividendErrors.NOTHING_TO_PAY) { payouts.request(checker, declaration) }
    }

    @Test
    fun `unpaid shares are paid first and the rest goes its own way`() {
        val society =
            fixture.society(
                flags = untaxed.copy(buildupInitial = "50", buildupMonths = 24),
                bylaws = mapOf("dividend_deducts_share_arrears" to true),
            )
        val behind = fixture.holder(society, "M-1", JANUARY to "480")
        val (declaration, checker) = society.posted("50")

        // Half of 1000 is due from admission: 240 is earned, 20 of it was still unpaid.
        assertEquals("20", totals.get(checker, declaration).arrearsToShares.plain())
        assertEquals("240", owed(checker, declaration))
        fixture.payOut(society, declaration, checker.actorId)
        assertEquals("500", held(behind))
        assertEquals(mapOf(behind to "PAYABLE"), routed(society, declaration))
        assertEquals("220", owed(checker, declaration))

        society.choose(behind, DividendPayoutRoute.REINVEST)
        fixture.payOut(society, declaration, checker.actorId)
        assertEquals("720", held(behind))
        assertEquals(
            listOf("20", "220"),
            movements(behind).filter { it.first == "REINVESTMENT" }.map { it.second },
        )
        assertEquals("240", moved(society, AccountRole.MEMBER_PAYABLE, "DEBIT"))
        val paid = checkNotNull(totals.get(checker, declaration).paid)
        val (route, reinvested) = paid.byRoute.entries.single()
        assertEquals(DividendPayoutRoute.REINVEST, route)
        assertEquals("220", reinvested.amount.plain())
        assertEquals("0", owed(checker, declaration))
    }

    private fun owed(
        reader: ShareActor,
        declaration: UUID,
    ): String =
        checkNotNull(totals.get(reader, declaration).paid)
            .owed.amount
            .plain()
            .orEmpty()

    @Test
    fun `unpaid shares are compulsory ones even when voluntary shares earned the dividend`() {
        val society =
            fixture.society(
                flags = untaxed.copy(buildupInitial = "50", buildupMonths = 24),
                bylaws = mapOf("dividend_deducts_share_arrears" to true),
            )
        val voluntary = fixture.shares.product(society.tenant, "VOL", ShareClass.VOLUNTARY)
        val (elsewhere, home) = listOf("B2", "B3").map { fixture.shares.branch(society.id, it) }
        // One has a compulsory account in a branch they have left since, the other has none.
        val moved = fixture.shares.member(society, "M-1", branch = elsewhere)
        fixture.shares.contribute(society, moved, "480")
        moveTo(moved, home)
        val without = fixture.shares.member(society, "M-2", branch = home)
        listOf(moved, without).forEach {
            fixture.shares.contribute(society, it, "1000", product = voluntary)
            fixture.shares.paidSince(it, JANUARY)
        }
        val (declaration, checker) = society.posted("50", voluntary)

        // Each earned 500. Half of 1000 is due: the first lacks 20 of it, the second all 500.
        payouts.request(checker, declaration)
        fixture.payOut(society, declaration, checker.actorId)

        mapOf(moved to elsewhere, without to home).forEach { (member, branch) ->
            val compulsory = accountOf(member, society.product)
            assertEquals(branch, compulsory.second)
            assertEquals("500", held(compulsory.first))
            assertEquals("1000", held(accountOf(member, voluntary).first))
        }
        assertEquals("520", moved(society, AccountRole.MEMBER_PAYABLE, "DEBIT"))
        // The rest is still owed, and asking again buys no unpaid shares twice.
        fixture.payOut(society, declaration, checker.actorId)
        assertEquals("520", moved(society, AccountRole.MEMBER_PAYABLE, "DEBIT"))
        assertEquals(setOf(accountOf(moved, voluntary).first), stillOwed(society, declaration))
    }

    @Test
    fun `a dividend that unpaid shares take whole is settled`() {
        val society =
            fixture.society(
                flags = untaxed.copy(buildupInitial = "50", buildupMonths = 24),
                bylaws = mapOf("dividend_deducts_share_arrears" to true),
            )
        val behind = fixture.holder(society, "M-1", JANUARY to "400")
        val (declaration, checker) = society.posted("8")

        fixture.payOut(society, declaration, checker.actorId)

        assertEquals("432", held(behind))
        assertEquals(mapOf(behind to "REINVEST"), routed(society, declaration))
        assertTrue(stillOwed(society, declaration).isEmpty())
        refused(DividendErrors.NOTHING_TO_PAY) { payouts.request(checker, declaration) }
    }

    @Test
    fun `a payout that paid nobody leaves the dividend reversible`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val (declaration, checker) = society.posted("8")
        payouts.request(checker, declaration)
        fixture.payOut(society, declaration, checker.actorId)

        val reverser = society.checker()
        fixture.shares.asOfficer(society, reverser.actorId, society.branch) {
            boundary.execute("dividend reversal test") {
                reversals.reverse(reverser, declaration, "Wrong rate")
            }
        }

        assertEquals("80", moved(society, AccountRole.MEMBER_PAYABLE, "DEBIT"))
        assertTrue(stillOwed(society, declaration).isEmpty())
        refused(DividendErrors.NOT_POSTED) { payouts.request(checker, declaration) }
    }

    @Test
    fun `a dividend is paid out of the account it was credited to, or not at all`() {
        val society = fixture.society(bylaws = reinvested)
        val account = fixture.holder(society, "M-1", YEAR_END to "1000")
        val (declaration, checker) = society.posted("8")
        val other = fixture.shares.products.mappingSetWithOtherPayable(society.tenant)
        fixture.shares.approveTerms(
            society.tenant,
            society.product,
            other,
            from = society.tenant.today.plusDays(1),
        )
        nextDay(society)

        refused(DividendErrors.PAYABLE_NOT_MAPPED) { payouts.request(checker, declaration) }
        // The terms may change after the request as well.
        assertFailsWith<JobFailureException> {
            fixture.payOut(society, declaration, checker.actorId)
        }

        assertEquals("1000", held(account))
        assertEquals(setOf(account), stillOwed(society, declaration))
    }

    @Test
    fun `a member who may hold no more shares is kept payable and holds nobody up`() {
        val society = fixture.society(bylaws = reinvested)
        val leaving = fixture.holder(society, "M-1", YEAR_END to "1000")
        val staying = fixture.holder(society, "M-2", YEAR_END to "500")
        val closed = fixture.holder(society, "M-3", YEAR_END to "100")
        val (declaration, checker) = society.posted("8")
        fixture.shares.setMemberStatus(member(leaving), "EXITING")
        close(closed)

        fixture.payOut(society, declaration, checker.actorId)

        assertEquals(
            mapOf(leaving to null, staying to "REINVEST", closed to null),
            routed(society, declaration),
        )
        assertEquals(setOf(leaving, closed), stillOwed(society, declaration))
        assertEquals("1000", held(leaving))
        assertEquals("540", held(staying))
    }

    @Test
    fun `the ownership cap holds a dividend back`() {
        val society = fixture.society(bylaws = reinvested)
        // Above the minimum share capital of 1000, below which the cap asks nothing.
        val large = fixture.holder(society, "M-1", YEAR_END to "1500")
        fixture.holder(society, "M-2", YEAR_END to "1000")
        val (declaration, checker) = society.posted("8")
        fixture.shares.products.publish(
            society.tenant,
            society.tenant.today.plusDays(1),
            untaxed.copy(maxOwnership = "20"),
        )
        nextDay(society)

        fixture.payOut(society, declaration, checker.actorId)

        assertTrue(large in stillOwed(society, declaration))
        assertEquals("1500", held(large))
    }

    @Test
    fun `a route is served by its module, or the money stays payable`() {
        val society = fixture.society(bylaws = mapOf(DEFAULT_ROUTE to "SAVINGS"))
        val saver = fixture.holder(society, "M-1", YEAR_END to "1000")
        val none = fixture.holder(society, "M-2", YEAR_END to "500")
        val (declaration, checker) = society.posted("8")
        val asked = mutableListOf<DividendPayment>()
        val savings =
            object : DividendPayout {
                override val route = DividendPayoutRoute.SAVINGS

                override fun pay(payment: DividendPayment): PostingReceipt? {
                    asked += payment
                    return receipt().takeIf { payment.shareAccountId == saver }
                }
            }

        runner(savings).run(society.id, declaration, checker.actorId)

        assertEquals(mapOf(saver to "SAVINGS", none to null), routed(society, declaration))
        assertEquals(setOf(none), stillOwed(society, declaration))
        val paid = asked.single { it.shareAccountId == saver }
        assertEquals("80", paid.amount.plain())
        assertEquals(society.branch, paid.branchId)
        assertEquals(checker.actorId, paid.actorId)
        assertTrue(paid.memberId.toString() !in paid.toString())

        // Nobody serves savings in the platform itself yet, and asking again pays nobody twice.
        fixture.payOut(society, declaration, checker.actorId)
        assertEquals("SAVINGS", routed(society, declaration)[saver])
    }

    @Test
    fun `an allocation is paid whole or not at all, and once`() {
        val society = fixture.society(bylaws = reinvested)
        val account = fixture.holder(society, "M-1", YEAR_END to "1000")
        val (declaration, checker) = society.posted("8")
        val proof = atomicity(society)
        val before = proof.snapshot()

        InjectedCommitFailure
            .install(
                owner = database.ownerDataSource,
                table = "journal_line",
                whenSql = "NEW.organisation_id = '${society.id}'",
            ).use {
                assertFailsWith<JobFailureException> {
                    fixture.payOut(society, declaration, checker.actorId)
                }
            }
        assertEquals(before, proof.snapshot())

        val moved =
            mapOf(
                "journal_entry" to 1L,
                "share_movement" to 1L,
                "dividend_allocation[ROUTED]" to 1L,
            )
        proof.assertLeavesNoTrace(moved) {
            fixture.payOut(society, declaration, checker.actorId)
        }
        assertEquals("1080", held(account))
        proof.assertLeavesNoTrace(emptyMap()) {
            fixture.payOut(society, declaration, checker.actorId)
        }
    }

    @Test
    fun `only a posted dividend is paid out, by someone who may approve one`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft = society.ready("8")
        val checker = society.checker()

        refused("forbidden") { payouts.request(society.maker, draft) }
        refused("resource_not_found") { payouts.request(checker, uuidV7()) }
        refused(DividendErrors.NOT_POSTED) { payouts.request(checker, draft) }
        fixture.payOut(society, draft, checker.actorId)
        assertTrue(page(society, draft, null).all { it.payoutRoute == null })
    }

    @Test
    fun `a choice is made at the account's branch, while the account is open`() {
        val society = fixture.society()
        val account = fixture.holder(society, "M-1", YEAR_END to "1000")
        val elsewhere = fixture.shares.branch(society.id, "B2")
        val stranger =
            fixture.shares.officer(society.id, SharePermissions.MOVEMENT_POST, branch = elsewhere)

        refused("forbidden") { society.choose(account, DividendPayoutRoute.CASH, stranger) }
        refused("forbidden") {
            society.choose(account, DividendPayoutRoute.CASH, society.maker.actorId)
        }
        refused("resource_not_found") { society.choose(uuidV7(), DividendPayoutRoute.CASH) }
        assertEquals(
            DividendPayoutRoute.CASH,
            society.choose(account, DividendPayoutRoute.CASH).dividendPayoutRoute,
        )
        assertNull(society.choose(account, null).dividendPayoutRoute)
        assertEquals(2, audited(account, "share_account.set_payout_route"))
        close(account)
        refused(ShareAccountErrors.ACCOUNT_CLOSED) {
            society.choose(account, DividendPayoutRoute.CASH)
        }
    }

    private val makers = mutableMapOf<UUID, ShareActor>()

    private val Society.maker: ShareActor
        get() = makers.getOrPut(id) { ShareActor(fixture.preparer(this), id) }

    private fun Society.checker() = ShareActor(fixture.checker(this), id)

    private fun Society.choose(
        account: UUID,
        route: DividendPayoutRoute?,
        by: UUID = poster,
    ) = routes.choose(ShareActor(by, id), account, route)

    /** A computed draft at [percent] with its evidence. */
    private fun Society.ready(
        percent: String,
        earning: UUID = product,
    ): UUID {
        val rates = listOf(DividendRate(earning, BigDecimal(percent)))
        val draft = dividends.declare(maker, fixture.appropriation(this), rates)
        fixture.compute(this, draft.id, draft.requestedRun)
        fixture.attachEvidence(this, draft.id)
        return draft.id
    }

    /** A dividend at [percent] in the ledger, and who approved it. */
    private fun Society.posted(
        percent: String,
        earning: UUID = product,
    ): Pair<UUID, ShareActor> {
        val draft = ready(percent, earning)
        val checker = checker()
        approvals.submit(maker, draft, null)
        approvals.approve(checker, draft)
        fixture.post(this, draft)
        return draft to checker
    }

    /** The runner of the job, with [provider] beside what the platform serves itself. */
    private fun runner(provider: DividendPayout) =
        DividendPayoutRunner(
            transactions,
            DividendPayoutSteps(
                bean<DividendDeclarationStore>(),
                bean<DividendPayoutStore>(),
                bean<ShareMovementService>(),
                bean<DividendMapping>(),
                listOf(provider),
                bean<SocietyPolicy>(),
                bean<ShareTenantLookup>(),
            ),
        )

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private fun receipt() =
        PostingReceipt(
            postingRequestId = uuidV7(),
            journalEntryId = uuidV7(),
            journalReference = "1",
            businessDate = YEAR_END,
            postedAt = Instant.EPOCH,
            lineCount = 2,
            replayed = false,
            journals = emptyList(),
        )

    private fun page(
        society: Society,
        declaration: UUID,
        route: DividendPayoutRoute?,
    ) = reads.allocations(society.maker, declaration, route, 0, 25).items

    private fun routed(
        society: Society,
        declaration: UUID,
    ) = page(society, declaration, null).associate { it.shareAccountId to it.payoutRoute?.name }

    /** The accounts the listing of what is payable names. */
    private fun stillOwed(
        society: Society,
        declaration: UUID,
    ) = page(society, declaration, DividendPayoutRoute.PAYABLE).map { it.shareAccountId }.toSet()

    /** The account of [product] that [member] has, and its branch. */
    private fun accountOf(
        member: UUID,
        product: UUID,
    ): Pair<UUID, UUID> =
        dsl
            .select(SHARE_ACCOUNT.ID, SHARE_ACCOUNT.BRANCH_ID)
            .from(SHARE_ACCOUNT)
            .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
            .and(SHARE_ACCOUNT.SHARE_PRODUCT_ID.eq(product))
            .fetchSingle { it.value1()!! to it.value2()!! }

    private fun nextDay(society: Society) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, society.tenant.today.plusDays(1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.id))
            .execute()
    }

    private fun moveTo(
        member: UUID,
        branch: UUID,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.HOME_BRANCH_ID, branch)
            .where(MEMBER.ID.eq(member))
            .execute()
    }

    private fun held(account: UUID): String? =
        dsl
            .select(SHARE_BALANCE.PAID_AMOUNT)
            .from(SHARE_BALANCE)
            .where(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(account))
            .fetchSingle()
            .value1()
            .plain()

    private fun member(account: UUID): UUID =
        dsl
            .select(SHARE_ACCOUNT.MEMBER_ID)
            .from(SHARE_ACCOUNT)
            .where(SHARE_ACCOUNT.ID.eq(account))
            .fetchSingle()
            .value1()!!

    /** Closes [account] as a row, as the exit of its member will. */
    private fun close(account: UUID) {
        dsl
            .update(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.STATUS, "CLOSED")
            .set(SHARE_ACCOUNT.CLOSED_ON, SHARE_ACCOUNT.OPENED_ON)
            .where(SHARE_ACCOUNT.ID.eq(account))
            .execute()
    }

    /** The type and amount of what moved [account], oldest first. */
    private fun movements(account: UUID): List<Pair<String?, String?>> =
        dsl
            .select(SHARE_MOVEMENT.MOVEMENT_TYPE, SHARE_MOVEMENT.AMOUNT)
            .from(SHARE_MOVEMENT)
            .where(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account))
            .orderBy(SHARE_MOVEMENT.ID)
            .fetch { it.value1() to it.value2().plain() }

    private fun moved(
        society: Society,
        role: AccountRole,
        side: String,
    ): String? =
        dsl
            .select(DSL.sum(JOURNAL_LINE.AMOUNT))
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(society.id))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(society.tenant.accounts.getValue(role)))
            .and(JOURNAL_LINE.DIRECTION.eq(side))
            .fetchSingle()
            .value1()
            .plain()

    private fun audited(
        resource: UUID,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ENTITY_ID.eq(resource).and(AUDIT_EVENT.ACTION.eq(action)),
        )

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("share_movement") {
                    val own = SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(SHARE_MOVEMENT, own).toLong()
                },
                AtomicityProbe("dividend_allocation[ROUTED]") {
                    val routed =
                        DIVIDEND_ALLOCATION.ORGANISATION_ID
                            .eq(society.id)
                            .and(DIVIDEND_ALLOCATION.STATUS.eq("ROUTED"))
                    it.fetchCount(DIVIDEND_ALLOCATION, routed).toLong()
                },
            ),
        )

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun BigDecimal?.plain(): String? = this?.stripTrailingZeros()?.toPlainString()

    private companion object {
        const val DEFAULT_ROUTE = "dividend_default_payout_route"
        val JANUARY: LocalDate = LocalDate.of(2092, 1, 15)
        val reinvested = mapOf(DEFAULT_ROUTE to "REINVEST")
    }
}
