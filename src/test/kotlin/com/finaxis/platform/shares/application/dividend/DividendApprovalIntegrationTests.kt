package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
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
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.DividendFixture.Companion.YEAR_END
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.adapter.outbound.persistence.JooqDividendDeclarationStore
import com.finaxis.platform.shares.application.query.DividendQueryService
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.DividendAllocationStatus
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A dividend from its submission to the ledger and back, on PostgreSQL (#562, ADR 0064 S6, S19,
 * S21): the gates, who may decide, what each member gets, and what a reversal undoes.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@Suppress("LongParameterList") // The beans the tests drive.
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DividendApprovalIntegrationTests(
    private val dsl: DSLContext,
    private val dividends: DividendDeclarationService,
    private val approvals: DividendApprovalService,
    private val reversals: DividendReversalService,
    private val reads: DividendQueryService,
    private val dependants: JooqDividendDeclarationStore,
    private val boundary: PostingTransactionBoundary,
    private val transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DividendFixture(context, dsl, database)
    private val taxed = PackFlags(dividendNeedsRegulator = false, dividendTax = "5")

    @Test
    fun `an approved dividend is owed to the members and its tax to the revenue authority`() {
        val society = fixture.society(flags = taxed)
        val steady = fixture.holder(society, "M-1", JANUARY to "1000")
        val late = fixture.holder(society, "M-2", YEAR_END to "505")
        val draft = society.ready("8")
        val checker = society.checker()

        approvals.submit(society.maker, draft, null)
        val approved = approvals.approve(checker, draft)
        assertEquals(DividendDeclarationStatus.APPROVED, approved.status)
        assertFalse(approved.decision.selfApproved)
        fixture.post(society, draft)

        // 1000 x 8% = 80, taxed 4; 505 x 8% = 40.40, taxed 2.02.
        assertEquals(
            mapOf(steady to listOf("4", "0", "76"), late to listOf("2.02", "0", "38.38")),
            splits(society, draft),
        )
        assertEquals(DividendDeclarationStatus.POSTED, status(society, draft))
        assertEquals("120.4", moved(society, AccountRole.DIVIDEND_RESERVE, "DEBIT"))
        assertEquals("120.4", moved(society, AccountRole.MEMBER_PAYABLE, "CREDIT"))
        assertEquals("6.02", moved(society, AccountRole.MEMBER_PAYABLE, "DEBIT"))
        assertEquals("6.02", moved(society, AccountRole.TAX_PAYABLE, "CREDIT"))
        assertEquals(setOf(checker.actorId), posters(society, draft))
    }

    @Test
    fun `an untaxed dividend posts one journal a product and a member who earns nothing stays`() {
        val society = fixture.society()
        val second = fixture.shares.product(society.tenant, "SEC")
        val first = fixture.holder(society, "M-1", YEAR_END to "1000")
        val other = fixture.holder(society, "M-2", YEAR_END to "1000", product = second)
        val tiny = fixture.holder(society, "M-3", YEAR_END to "0.05")
        val draft = society.ready("8", second to "2")

        society.approve(draft)
        fixture.post(society, draft)

        val rows = allocations(society, draft)
        assertEquals(setOf(first, other), rows.filter { it.split != null }.accounts())
        assertTrue(rows.all { it.taxJournalEntryId == null })
        assertEquals(2, rows.mapNotNull { it.journalEntryId }.distinct().size)
        val nothing = rows.filter { it.status == DividendAllocationStatus.COMPUTED }
        assertEquals(setOf(tiny), nothing.accounts())
        assertEquals(DividendDeclarationStatus.POSTED, status(society, draft))
    }

    @Test
    fun `the by-laws may have the dividend pay the shares a member is behind with first`() {
        val buildup = taxed.copy(buildupInitial = "50", buildupMonths = 24)
        val society =
            fixture.society(
                flags = buildup,
                bylaws = mapOf("dividend_deducts_share_arrears" to true),
            )
        val far = fixture.holder(society, "M-1", JANUARY to "100")
        val near = fixture.holder(society, "M-2", JANUARY to "480")
        val even = fixture.holder(society, "M-3", JANUARY to "500")
        val draft = society.ready("50")

        society.approve(draft)
        fixture.post(society, draft)

        // Half of 1000 is due from admission, so 400, 20 and nothing are owed.
        assertEquals(
            mapOf(
                far to listOf("2.5", "47.5", "0"),
                near to listOf("12", "20", "208"),
                even to listOf("12.5", "0", "237.5"),
            ),
            splits(society, draft),
        )
        // What goes to shares stays payable to the member until it is turned into shares (#564).
        assertEquals("540", moved(society, AccountRole.MEMBER_PAYABLE, "CREDIT"))
        assertNull(moved(society, AccountRole.SHARE_CAPITAL, "DEBIT"))
    }

    @Test
    fun `a dividend is submitted only with its figures, its evidence and enough money`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft =
            dividends
                .declare(society.maker, fixture.appropriation(society, "50"), society.at("8"))
                .id

        fun submit() = approvals.submit(society.maker, draft, null)

        refused(DividendErrors.NOT_COMPUTED) { submit() }
        fixture.compute(society, draft, 1)
        refused(DividendErrors.EXCEEDS_APPROPRIATION) { submit() }
        dividends.setRates(society.maker, draft, society.at("0"))
        fixture.compute(society, draft, 2)
        refused(DividendErrors.NOT_COMPUTED) { submit() }
        dividends.setRates(society.maker, draft, society.at("5"))
        fixture.compute(society, draft, 3)
        refused(DividendErrors.EVIDENCE_MISSING) { submit() }
        fixture.attachEvidence(society, draft)
        listOf(" ", "x".repeat(201)).forEach {
            refused(DividendErrors.REGULATOR_REFERENCE_INVALID) {
                approvals.submit(society.maker, draft, it)
            }
        }

        assertEquals(DividendDeclarationStatus.PENDING_APPROVAL, submit().status)
        refused(DividendErrors.NOT_DRAFT) { submit() }
        refused(DividendErrors.NOT_DRAFT) { dividends.cancel(society.maker, draft) }
    }

    @Test
    fun `the regulator's approval is named where the pack asks for it and its keys are needed`() {
        val society =
            fixture.society(flags = PackFlags(dividendNeedsRegulator = true, dividendTax = "5"))
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft = society.ready("8")
        refused(DividendErrors.REGULATOR_APPROVAL_REQUIRED) {
            approvals.submit(society.maker, draft, null)
        }
        val sent = approvals.submit(society.maker, draft, "SASRA/1")
        assertEquals("SASRA/1", sent.decision.regulatorApprovalReference)

        val silent = fixture.society(flags = PackFlags())
        fixture.holder(silent, "M-1", YEAR_END to "1000")
        val other = silent.ready("8")
        refused("regulatory.parameter_missing") { approvals.submit(silent.maker, other, "R") }
    }

    @Test
    fun `the reserve that was filled has to be the one the shares are mapped to`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val elsewhere =
            fixture.appropriation(society, reserve = AccountRole.SHARE_CAPITAL)
        val draft = society.ready("8", appropriation = elsewhere)

        refused(DividendErrors.RESERVE_NOT_MAPPED) { approvals.submit(society.maker, draft, null) }
    }

    @Test
    fun `a second person approves until the society switches that off`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val sole = ShareActor(fixture.soleOfficer(society), society.id)
        val draft = society.ready("8", by = sole)
        approvals.submit(sole, draft, null)

        refused(DividendErrors.SELF_DECISION) { approvals.approve(sole, draft) }
        refused(DividendErrors.SELF_DECISION) { approvals.sendBack(sole, draft, "No") }
        fixture.shares.switchDividends(society, on = false)
        refused(DividendErrors.SELF_DECISION) { approvals.sendBack(sole, draft, "No") }
        assertTrue(approvals.approve(sole, draft).decision.selfApproved)

        val approvalRows = audited(draft).filter { it.action == "dividend.approve" }
        assertEquals(listOf("DENIED", "SUCCESS"), approvalRows.map { it.outcome })
        assertEquals("HIGH", approvalRows.last().severity)
        assertTrue(
            approvalRows
                .last()
                .metadataJsonb
                .toString()
                .contains("selfApproved"),
        )
    }

    @Test
    fun `a pending dividend is withdrawn by its submitter and returned by someone else`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft = society.ready("8")
        val other = ShareActor(fixture.preparer(society), society.id)
        refused(DividendErrors.NOT_PENDING) { approvals.withdraw(society.maker, draft) }
        approvals.submit(society.maker, draft, null)

        refused(DividendErrors.NOT_SUBMITTER) { approvals.withdraw(other, draft) }
        val back = approvals.withdraw(society.maker, draft)
        assertEquals(DividendDeclarationStatus.DRAFT, back.status)
        assertNull(back.decision.submittedBy)

        approvals.submit(society.maker, draft, null)
        val returned = approvals.sendBack(society.checker(), draft, "Check the rates")
        assertEquals(DividendDeclarationStatus.DRAFT, returned.status)
        assertEquals("Check the rates", returned.decision.returnReason)
        assertNull(approvals.submit(society.maker, draft, null).decision.returnReason)
        assertTrue(audited(draft).none { "${it.metadataJsonb}".contains("Check the rates") })
    }

    @Test
    fun `an approval is judged again on what holds that day`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft = society.ready("8")
        approvals.submit(society.maker, draft, null)
        fixture.shares.products.approveBylaws(
            society.tenant,
            mapOf(
                "dividend_basis" to "WEIGHTED_AVERAGE",
                "dividend_eligibility" to "HOLDER_AT_YEAR_END",
            ),
        )
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, society.tenant.today.plusDays(1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.id))
            .execute()

        refused(DividendErrors.TERMS_CHANGED) { approvals.approve(society.checker(), draft) }
        assertEquals(DividendDeclarationStatus.PENDING_APPROVAL, status(society, draft))
    }

    @Test
    fun `the job posts nothing twice and a batch that fails leaves nothing behind`() {
        val society = fixture.society(flags = taxed)
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft = society.ready("8")
        val proof = atomicity(society)
        val before = proof.snapshot()
        fixture.post(society, draft)
        assertEquals(before, proof.snapshot(), "a draft is not posted")
        society.approve(draft)

        InjectedCommitFailure
            .install(
                owner = database.ownerDataSource,
                table = "journal_line",
                whenSql = "NEW.organisation_id = '${society.id}'",
            ).use { assertFailsWith<JobFailureException> { fixture.post(society, draft) } }
        assertEquals(before, proof.snapshot())
        assertEquals(DividendDeclarationStatus.APPROVED, status(society, draft))

        val moved =
            mapOf(
                "journal_entry" to 2L,
                "dividend_allocation[POSTED]" to 1L,
                "dividend_declaration[POSTED]" to 1L,
            )
        proof.assertLeavesNoTrace(moved) { fixture.post(society, draft) }
        proof.assertLeavesNoTrace(emptyMap()) { fixture.post(society, draft) }
    }

    @Test
    fun `a posted dividend is reversed whole by someone who neither made nor approved it`() {
        val society = fixture.society(flags = taxed)
        fixture.holder(society, "M-1", YEAR_END to "1000")
        fixture.holder(society, "M-2", YEAR_END to "500")
        val sole = ShareActor(fixture.soleOfficer(society), society.id)
        val appropriation = fixture.appropriation(society)
        val draft = society.ready("8", by = sole, appropriation = appropriation)
        val approver = society.approve(draft, sole)
        val reverser = society.checker()
        refused(DividendErrors.NOT_REVERSIBLE) { society.reverse(reverser, draft) }
        fixture.post(society, draft)

        refused(DividendErrors.SELF_DECISION) { society.reverse(sole, draft) }
        refused("accounting.journal_self_reversal") { society.reverse(approver, draft) }
        assertTrue(dependants.restOn(society.id, appropriation))
        val reversed = society.reverse(reverser, draft)

        assertEquals(DividendDeclarationStatus.REVERSED, reversed.status)
        assertEquals("Wrong rate", reversed.decision.reversalReason)
        listOf(
            AccountRole.DIVIDEND_RESERVE,
            AccountRole.MEMBER_PAYABLE,
            AccountRole.TAX_PAYABLE,
        ).forEach {
            assertEquals(moved(society, it, "DEBIT"), moved(society, it, "CREDIT"), it.name)
        }
        assertTrue(
            allocations(society, draft).all { it.status == DividendAllocationStatus.REVERSED },
        )
        assertFalse(dependants.restOn(society.id, appropriation))
        refused(DividendErrors.NOT_REVERSIBLE) { society.reverse(reverser, draft) }
    }

    @Test
    fun `nothing is reversed once a member was paid out`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", YEAR_END to "1000")
        val draft = society.ready("8")
        society.approve(draft)
        fixture.post(society, draft)
        dsl
            .update(DIVIDEND_ALLOCATION)
            .set(DIVIDEND_ALLOCATION.STATUS, "ROUTED")
            .set(DIVIDEND_ALLOCATION.PAYOUT_ROUTE, "PAYABLE")
            .where(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(draft))
            .execute()

        refused(DividendErrors.NOT_REVERSIBLE) { society.reverse(society.checker(), draft) }
    }

    @Test
    fun `every act asks for its permission before it looks`() {
        val society = fixture.society()
        val preparer = society.maker
        val checker = society.checker()
        val unknown = uuidV7()

        listOf<() -> Unit>(
            { approvals.attachEvidence(checker, unknown, ByteArray(1), "application/pdf") },
            { approvals.submit(checker, unknown, null) },
            { approvals.withdraw(checker, unknown) },
            { approvals.sendBack(preparer, unknown, "No") },
            { approvals.approve(preparer, unknown) },
            { society.reverse(preparer, unknown) },
        ).forEach { refused("forbidden", it) }
        refused("resource_not_found") { approvals.approve(checker, unknown) }
        refused("resource_not_found") { approvals.submit(preparer, unknown, null) }
        refused("resource_not_found") { society.reverse(checker, unknown) }
        refused("resource_not_found") { reads.capitalEvidence(checker, unknown) }
    }

    private val makers = mutableMapOf<UUID, ShareActor>()

    private val Society.maker: ShareActor
        get() = makers.getOrPut(id) { ShareActor(fixture.preparer(this), id) }

    private fun Society.checker() = ShareActor(fixture.checker(this), id)

    private fun Society.at(percent: String) = listOf(DividendRate(product, BigDecimal(percent)))

    /** A computed draft at [percent] with its evidence. */
    private fun Society.ready(
        percent: String,
        vararg more: Pair<UUID, String>,
        by: ShareActor = maker,
        appropriation: UUID = fixture.appropriation(this),
    ): UUID {
        val rates = at(percent) + more.map { (id, rate) -> DividendRate(id, BigDecimal(rate)) }
        val draft = dividends.declare(by, appropriation, rates)
        fixture.compute(this, draft.id, draft.requestedRun)
        fixture.attachEvidence(this, draft.id)
        return draft.id
    }

    /** Submits [draft] as [by] and approves it as someone else, who is returned. */
    private fun Society.approve(
        draft: UUID,
        by: ShareActor = maker,
    ): ShareActor {
        approvals.submit(by, draft, null)
        return checker().also { approvals.approve(it, draft) }
    }

    private fun Society.reverse(
        actor: ShareActor,
        draft: UUID,
    ): DividendDeclaration =
        fixture.shares.asOfficer(this, actor.actorId, branch) {
            boundary.execute("dividend reversal test") {
                reversals.reverse(actor, draft, "Wrong rate")
            }
        }

    private fun status(
        society: Society,
        draft: UUID,
    ) = reads.get(society.maker, draft).declaration.status

    private fun allocations(
        society: Society,
        draft: UUID,
    ) = reads.allocations(society.maker, draft, null, 0, 25).items

    private fun List<DividendAllocation>.accounts() = map { it.shareAccountId }.toSet()

    /** The tax, what goes to shares and the net, by account. */
    private fun splits(
        society: Society,
        draft: UUID,
    ): Map<UUID, List<String?>> =
        allocations(society, draft).associate { row ->
            val split = checkNotNull(row.split)
            row.shareAccountId to
                listOf(split.withholdingTax, split.arrearsToShares, split.net).map { it.plain() }
        }

    /** What stands on [side] of the account of [role], or null for nothing. */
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

    private fun posters(
        society: Society,
        draft: UUID,
    ): Set<UUID?> {
        val journals =
            allocations(society, draft)
                .flatMap { listOfNotNull(it.journalEntryId, it.taxJournalEntryId) }
        return dsl
            .select(JOURNAL_ENTRY.CREATED_BY)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.`in`(journals))
            .fetchSet(JOURNAL_ENTRY.CREATED_BY)
    }

    private fun audited(draft: UUID) =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ENTITY_ID.eq(draft))
            .orderBy(AUDIT_EVENT.EVENT_TIME)
            .fetch()

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("dividend_allocation[POSTED]") {
                    val posted =
                        DIVIDEND_ALLOCATION.ORGANISATION_ID
                            .eq(society.id)
                            .and(DIVIDEND_ALLOCATION.STATUS.eq("POSTED"))
                    it.fetchCount(DIVIDEND_ALLOCATION, posted).toLong()
                },
                AtomicityProbe("dividend_declaration[POSTED]") {
                    val posted =
                        DIVIDEND_DECLARATION.ORGANISATION_ID
                            .eq(society.id)
                            .and(DIVIDEND_DECLARATION.STATUS.eq("POSTED"))
                    it.fetchCount(DIVIDEND_DECLARATION, posted).toLong()
                },
            ),
        )

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun BigDecimal?.plain(): String? = this?.stripTrailingZeros()?.toPlainString()

    private companion object {
        val JANUARY: LocalDate = LocalDate.of(2092, 1, 15)
    }
}
