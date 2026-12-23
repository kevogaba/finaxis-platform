package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.appropriation.AppropriationFixture.Draft
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A closed year's surplus is appropriated on the real services, engine, policy and PostgreSQL
 * (#524, ADR 0061 D11). The pack holding the statutory percentage is the test's own.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// One scenario fixture shares the Spring context; splitting the class would copy it.
@Suppress("TooManyFunctions", "LargeClass")
class SurplusAppropriationIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
    context: ApplicationContext,
) {
    private val fx = AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context)
    private val probe = LockOverlapProbe(dsl)
    private val limits = AuthorityLimitRows(dsl)

    @Test
    fun `approval posts one head-office journal out of retained earnings and records the rule`() {
        val s = fx.closedYear("sa-post")
        val submitted = fx.submitted(s)

        val posted = fx.approve(s, submitted.id)

        assertEquals(AppropriationStatus.POSTED, posted.appropriation.status)
        assertEquals(0, BigDecimal("20").compareTo(posted.appropriation.minimumPercent))
        assertNotNull(posted.appropriation.packVersionId)
        assertEquals(0, BigDecimal("5000").compareTo(posted.appropriation.netSurplus))
        val journals = appropriationJournals(s)
        assertEquals(1, journals.size)
        assertEquals(null, journals.single().second, "head office, whatever the branches hold")
        assertEquals(
            mapOf(
                s.retained to ("DEBIT" to "1500"),
                s.statutory to ("CREDIT" to "1000"),
                s.general to ("CREDIT" to "500"),
            ),
            linesOf(journals.single().first),
        )
    }

    @Test
    fun `a statutory line one minor unit short is refused and the exact one passes`() {
        val s = fx.closedYear("sa-minimum")
        val short = fx.create(s, fx.input(s, Draft(statutory = "999.99")))

        val refusal =
            refused(PostingErrorCodes.RESERVE_TRANSFER_BELOW_MINIMUM) { fx.submit(s, short.id) }

        assertTrue(refusal.safeDetail.none(Char::isDigit), refusal.safeDetail)
        assertEquals(
            AppropriationStatus.PENDING_APPROVAL,
            fx.submitted(s, fx.input(s, Draft(statutory = "1000"))).status,
        )
    }

    @Test
    fun `approval judges the minimum again, on the pack in force when it is made`() {
        val s = fx.closedYear("sa-pack-change")
        val submitted = fx.submitted(s)
        fx.bind(s, fx.publish("30"))

        refused(PostingErrorCodes.RESERVE_TRANSFER_BELOW_MINIMUM) { fx.approve(s, submitted.id) }

        assertEquals(emptyList(), appropriationJournals(s))
    }

    @Test
    fun `without the value or a binding nothing is submitted, approved or written`() {
        val s = fx.closedYear("sa-no-value", percent = null)
        val draft = fx.create(s)
        refused("regulatory.parameter_missing") { fx.submit(s, draft.id) }

        fx.bind(s, fx.publish("20"))
        fx.submit(s, draft.id)
        fx.bind(s, fx.publish(null))
        refused("regulatory.parameter_missing") { fx.approve(s, draft.id) }
        fx.unbind(s)
        refused("regulatory.binding_missing") { fx.approve(s, draft.id) }

        assertEquals(emptyList(), appropriationJournals(s))
    }

    @Test
    fun `a posting date before the version that adds the value is refused, after it accepted`() {
        val s = fx.closedYear("sa-version")
        val pack = fx.publish(null)
        fx.publishVersion(pack, "20", s.postingDate)
        fx.bind(s, pack)
        val early = fx.create(s, fx.input(s, Draft(postingDate = s.postingDate.minusDays(1))))
        refused("regulatory.parameter_missing") { fx.submit(s, early.id) }

        assertEquals(AppropriationStatus.PENDING_APPROVAL, fx.submitted(s).status)
    }

    @Test
    fun `a loss year may still move earlier earnings, with no statutory line`() {
        val s = fx.tenant("sa-loss")
        fx.post(s, s.retained, PostingSide.CREDIT, "3000", entryType = JournalEntryType.OPENING)
        fx.post(s, s.expense, PostingSide.DEBIT, "600")
        fx.endYear(s)
        fx.close(s)
        fx.bind(s, fx.publish("20"))

        val posted =
            fx.approve(
                s,
                fx.submitted(s, fx.input(s, Draft(statutory = null, transfer = "500"))).id,
            )

        assertEquals(0, BigDecimal("-600").compareTo(posted.appropriation.netSurplus))
        assertEquals(2, linesOf(appropriationJournals(s).single().first).size)
    }

    @Test
    fun `no more than retained earnings holds is taken`() {
        val s = fx.closedYear("sa-over")
        val draft = fx.create(s, fx.input(s, Draft(transfer = "4000.01")))

        refused(PostingErrorCodes.APPROPRIATION_EXCEEDS_RETAINED_EARNINGS) {
            fx.submit(s, draft.id)
        }
        fx.submitted(s, fx.input(s, Draft(transfer = "4000")))
    }

    @Test
    fun `the ledger's surplus needs a closed year named by its last day`() {
        val s = fx.tenant("sa-open")
        fx.post(s, s.income, PostingSide.CREDIT, "5000")
        refused(PostingErrorCodes.APPROPRIATION_YEAR_NOT_CLOSED) { fx.create(s) }
        fx.endYear(s)
        fx.close(s)

        refused(PostingErrorCodes.APPROPRIATION_YEAR_NOT_CLOSED) {
            fx.create(s, fx.input(s, Draft(yearEnd = s.yearEnd.minusMonths(1))))
        }
    }

    @Test
    fun `a re-closed year counts both closing journals, and a change after submission refuses`() {
        val s = fx.closedYear("sa-reclose")
        val submitted = fx.submitted(s)
        fx.reopen(s)
        fx.post(s, s.income, PostingSide.CREDIT, "100")
        fx.close(s)

        refused(PostingErrorCodes.APPROPRIATION_SURPLUS_CHANGED) { fx.approve(s, submitted.id) }

        val again = fx.create(s)
        assertEquals(0, BigDecimal("5100").compareTo(again.netSurplus))
    }

    @Test
    fun `a year on or before the opening cannot come from the ledger, and may be declared`() {
        val s = fx.tenant("sa-declared")
        fx.endYear(s)
        fx.openingAsOf(s, s.yearEnd)
        fx.close(s)
        fx.bind(s, fx.publish("20"))

        refused(PostingErrorCodes.APPROPRIATION_SURPLUS_NOT_IN_LEDGER) { fx.create(s) }

        val declared = fx.input(s, Draft(source = SurplusSource.DECLARED, declared = "5000"))
        val posted = fx.approve(s, fx.submitted(s, declared).id)
        assertEquals(AppropriationStatus.POSTED, posted.appropriation.status)
    }

    @Test
    fun `a declared surplus is refused with no opening and after the opening's date`() {
        val s = fx.closedYear("sa-no-opening")
        val declared = fx.input(s, Draft(source = SurplusSource.DECLARED, declared = "5000"))
        refused(PostingErrorCodes.APPROPRIATION_DECLARED_SURPLUS_NOT_ALLOWED) {
            fx.create(s, declared)
        }

        val later = fx.tenant("sa-early-opening")
        fx.endYear(later)
        fx.openingAsOf(later, later.yearEnd.minusMonths(1))
        refused(PostingErrorCodes.APPROPRIATION_DECLARED_SURPLUS_NOT_ALLOWED) {
            fx.create(
                later,
                fx.input(later, Draft(source = SurplusSource.DECLARED, declared = "1")),
            )
        }
    }

    @Test
    fun `an unknown account and a missing statutory account are named`() {
        val s = fx.closedYear("sa-accounts")
        val unknown = fx.input(s).copy(transfers = listOf(AppropriationTransfer(uuidV7(), ONE)))
        refused(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND) { fx.create(s, unknown) }
        dsl.execute("UPDATE public.gl_account SET designation = NULL WHERE id = ?", s.statutory)

        refused(PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_MISSING) { fx.create(s) }
    }

    @Test
    fun `the maker cannot decide their own, another cannot edit it, and each is recorded`() {
        val s = fx.closedYear("sa-maker")
        val draft = fx.create(s)
        refused(PostingErrorCodes.APPROPRIATION_NOT_THE_MAKER) {
            fx.submit(s, draft.id, actor = s.checker)
        }
        fx.submit(s, draft.id)
        refused(PostingErrorCodes.APPROPRIATION_SELF_APPROVAL) {
            fx.approve(s, draft.id, actor = s.maker)
        }

        assertEquals(
            listOf("appropriation.submit", "appropriation.approve"),
            denied(draft.id).map { it.first },
        )
        denied(draft.id).forEach { (_, metadata) ->
            assertTrue("1500" !in metadata && "1000" !in metadata, metadata)
        }
    }

    @Test
    fun `an approval over the checker's limit is refused`() {
        val s = fx.closedYear("sa-limit")
        val submitted = fx.submitted(s)
        limits.approved(
            LimitRow(
                organisation = s.organisationId,
                subject = s.checker,
                operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                amount = "1499.99",
                from = s.tenant.businessDate,
                proposedBy = limits.newUser(),
                decidedBy = limits.newUser(),
                subjectType = AuthoritySubjectType.USER,
            ),
        )

        refused(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED) { fx.approve(s, submitted.id) }

        assertEquals(listOf("appropriation.approve"), denied(submitted.id).map { it.first })
    }

    @Test
    fun `a year is appropriated once, and again after the first is reversed`() {
        val s = fx.closedYear("sa-once")
        val first = fx.submitted(s)
        val second = fx.submitted(s)
        fx.approve(s, first.id)
        refused(PostingErrorCodes.APPROPRIATION_EXISTS) { fx.approve(s, second.id) }
        refused(PostingErrorCodes.APPROPRIATION_SELF_REVERSAL) {
            fx.reverse(s, first.id, actor = s.maker)
        }
        refused(PostingErrorCodes.APPROPRIATION_SELF_REVERSAL) {
            fx.reverse(s, first.id, actor = s.checker)
        }
        refused(PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL) {
            fx.reverse(s, first.id, date = s.postingDate.minusDays(1))
        }

        assertEquals(
            AppropriationStatus.REVERSED,
            fx.reverse(s, first.id).appropriation.status,
        )
        assertEquals(AppropriationStatus.POSTED, fx.approve(s, second.id).appropriation.status)
    }

    @Test
    fun `the appropriation journal is reversed only through its appropriation`() {
        val s = fx.closedYear("sa-generic-reversal")
        fx.approve(s, fx.submitted(s).id)
        val journal = appropriationJournals(s).single().first

        refused(PostingErrorCodes.APPROPRIATION_JOURNAL_NOT_REVERSIBLE) {
            fx.reverseJournal(s, journal)
        }
    }

    @Test
    fun `an old manual journal on retained earnings can still be reversed`() {
        val s = fx.tenant("sa-old-manual")
        designate(s.retained, null)
        fx.post(s, s.retained, PostingSide.CREDIT, "40", entryType = JournalEntryType.MANUAL)
        designate(s.retained, "RETAINED_EARNINGS")
        val journal =
            dsl
                .select(JOURNAL_ENTRY.ID)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(s.organisationId))
                .fetchSingle(JOURNAL_ENTRY.ID)!!

        fx.reverseJournal(s, journal)
    }

    private fun designate(
        account: UUID,
        designation: String?,
    ) {
        dsl.execute(
            "UPDATE public.gl_account SET designation = ? WHERE id = ?",
            designation,
            account,
        )
    }

    @Test
    fun `the year cannot be reopened while its appropriation is posted`() {
        val s = fx.closedYear("sa-reopen")
        val posted: SurplusAppropriation = fx.approve(s, fx.submitted(s).id).appropriation

        refused(PostingErrorCodes.FISCAL_YEAR_APPROPRIATED) { fx.reopen(s) }

        fx.reverse(s, posted.id)
        fx.reopen(s)
    }

    @Test
    fun `a reopen racing an approval waits for it and is then refused`() {
        val s = fx.closedYear("sa-race")
        val submitted = fx.submitted(s)
        val approved = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val approval =
                executor.submit {
                    fx.reversalFixture.atTenantLevel(s.tenant, s.checker) {
                        fx.postings.execute("Approving a surplus appropriation") {
                            fx.posting.approve(
                                fx.context(s, s.checker),
                                submitted.id,
                                null,
                            )
                            holderPid.set(probe.currentBackendPid())
                            approved.countDown()
                            check(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                }
            check(approved.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val reopen = executor.submit { fx.reopen(s) }
            probe.awaitBlockedBehind(holderPid.get())
            release.countDown()
            approval.get(WAIT_SECONDS, TimeUnit.SECONDS)
            val failure =
                assertFailsWith<ExecutionException> { reopen.get(WAIT_SECONDS, TimeUnit.SECONDS) }
            assertEquals(
                PostingErrorCodes.FISCAL_YEAR_APPROPRIATED,
                (failure.cause as ApplicationException).code,
            )
        }
    }

    private fun refused(
        code: String,
        block: () -> Unit,
    ): ApplicationException {
        val refusal = assertFailsWith<ApplicationException> { block() }
        assertEquals(code, refusal.code)
        return refusal
    }

    /** Each appropriation journal of the tenant, with its branch. */
    private fun appropriationJournals(s: AppropriationFixture.Scenario): List<Pair<UUID, UUID?>> =
        dsl
            .select(JOURNAL_ENTRY.ID, JOURNAL_ENTRY.BRANCH_ID)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(s.organisationId))
            .and(JOURNAL_ENTRY.ENTRY_TYPE.eq(JournalEntryType.APPROPRIATION.name))
            .fetch()
            .map { it.value1()!! to it.value2() }

    private fun linesOf(journal: UUID): Map<UUID, Pair<String, String>> =
        dsl
            .select(JOURNAL_LINE.GL_ACCOUNT_ID, JOURNAL_LINE.DIRECTION, JOURNAL_LINE.AMOUNT)
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
            .fetch()
            .associate {
                it.value1()!! to (
                    it.value2()!! to
                        it
                            .value3()!!
                            .stripTrailingZeros()
                            .toPlainString()
                )
            }

    /** The `DENIED` rows of one appropriation: action and metadata, oldest first. */
    private fun denied(appropriationId: UUID): List<Pair<String, String>> =
        dsl
            .select(AUDIT_EVENT.ACTION, AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ENTITY_ID.eq(appropriationId))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch()
            .map { it.value1()!! to it.value2()?.data().orEmpty() }

    private companion object {
        val ONE: BigDecimal = BigDecimal.ONE
        const val WAIT_SECONDS = 60L
    }
}
