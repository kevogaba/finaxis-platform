package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.appropriation.AppropriationFixture.Draft
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The refusals around an appropriation (#524): a declared surplus the calendar or the ledger
 * contradicts, concurrent approvals, the reverser's limit and view, the system actor and a stale
 * amendment.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SurplusAppropriationGuardIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
    context: ApplicationContext,
) {
    private val fx = AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context)
    private val probe = LockOverlapProbe(dsl)
    private val limits = AuthorityLimitRows(dsl)

    @Test
    fun `a declared year inside the calendar is named by its last day`() {
        val s = opened("sag-inside")
        fx.close(s)
        val inside = declared(s).copy(yearEnd = s.yearEnd.minusDays(1))

        refused(PostingErrorCodes.APPROPRIATION_YEAR_NOT_CLOSED) {
            fx.create(s, fx.input(s, inside))
        }
    }

    @Test
    fun `a declared year the ledger holds open is refused`() {
        val s = opened("sag-open")

        refused(PostingErrorCodes.APPROPRIATION_YEAR_NOT_CLOSED) {
            fx.create(s, fx.input(s, declared(s)))
        }
    }

    @Test
    fun `a declared surplus is refused when the ledger holds the year's close`() {
        val s = opened("sag-ledger")
        fx.post(s, s.income, PostingSide.CREDIT, "100")
        fx.close(s)

        refused(PostingErrorCodes.APPROPRIATION_DECLARED_SURPLUS_NOT_ALLOWED) {
            fx.create(s, fx.input(s, declared(s)))
        }
    }

    @Test
    fun `a close whose income and expense net to zero is a close, of a surplus of zero`() {
        val s = opened("sag-even")
        fx.post(s, s.income, PostingSide.CREDIT, "100")
        fx.post(s, s.expense, PostingSide.DEBIT, "100")
        fx.close(s)

        refused(PostingErrorCodes.APPROPRIATION_DECLARED_SURPLUS_NOT_ALLOWED) {
            fx.create(s, fx.input(s, declared(s)))
        }
        assertEquals(0, fx.create(s).netSurplus.signum())
    }

    @Test
    fun `one request approved twice at once posts once`() {
        val s = fx.closedYear("sag-twice")
        val submitted = fx.submitted(s)

        assertEquals(
            PostingErrorCodes.APPROPRIATION_TRANSITION_NOT_ALLOWED,
            loserOfApprovals(s, submitted.id, submitted.id),
        )
    }

    @Test
    fun `two requests for one year approved at once post once`() {
        val s = fx.closedYear("sag-two")
        val first = fx.submitted(s)
        val second = fx.submitted(s)

        assertEquals(
            PostingErrorCodes.APPROPRIATION_EXISTS,
            loserOfApprovals(s, first.id, second.id),
        )
    }

    @Test
    fun `a reversal over the reverser's limit is refused`() {
        val s = fx.closedYear("sag-limit")
        val posted = fx.approve(s, fx.submitted(s).id).appropriation
        limits.approved(
            LimitRow(
                organisation = s.organisationId,
                subject = s.third,
                operationClass = AuthorityOperationClass.JOURNAL_REVERSE,
                amount = "1499.99",
                from = s.tenant.businessDate,
                proposedBy = limits.newUser(),
                decidedBy = limits.newUser(),
                subjectType = AuthoritySubjectType.USER,
            ),
        )

        refused(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED) { fx.reverse(s, posted.id) }
    }

    @Test
    fun `a reversal, which answers with the appropriation, also needs its view`() {
        val s = fx.closedYear("sag-view")
        val posted = fx.approve(s, fx.submitted(s).id).appropriation
        denyView(s, s.third)

        refused("forbidden") { fx.reverse(s, posted.id) }
    }

    @Test
    fun `cancelling a stranded draft, which answers with it, also needs its view`() {
        val s = fx.closedYear("sag-stranded-view")
        val draft = fx.create(s)
        denyView(s, s.third)

        refused("forbidden") {
            fx.reversalFixture.atTenantLevel(s.tenant, s.third) {
                fx.preparation.cancelStranded(fx.context(s, s.third), draft.id, "The maker left")
            }
        }

        assertEquals(AppropriationStatus.PENDING_APPROVAL, fx.submit(s, draft.id).status)
    }

    @Test
    fun `the system actor neither prepares nor approves`() {
        val s = fx.closedYear("sag-system")
        val submitted = fx.submitted(s)

        refused(PostingErrorCodes.SYSTEM_ACTOR_REFUSED) {
            fx.create(s, actor = SystemActor.ID)
        }
        refused(PostingErrorCodes.SYSTEM_ACTOR_REFUSED) {
            fx.approve(s, submitted.id, actor = SystemActor.ID)
        }
    }

    @Test
    fun `an amendment from a stale row version is refused`() {
        val s = fx.closedYear("sag-stale")
        val draft = fx.create(s)
        amend(s, draft.id, draft.rowVersion)

        refused(PostingErrorCodes.APPROPRIATION_STALE) { amend(s, draft.id, draft.rowVersion) }
    }

    @Test
    fun `a year outside the calendar within twelve months of a posted one is refused`() {
        val s = opened("sag-near")
        fx.approve(s, fx.submitted(s, before(s, FIRST)).id)

        listOf(FIRST, FIRST.plusDays(1), FIRST.minusDays(1), FIRST.plusYears(1).minusDays(1))
            .forEach {
                refused(PostingErrorCodes.APPROPRIATION_DECLARED_YEAR_OVERLAPS) {
                    fx.create(s, before(s, it))
                }
            }
        fx.create(s, before(s, FIRST.plusYears(1)))
        fx.create(s, before(s, FIRST.minusYears(1)))
    }

    @Test
    fun `the rule is judged again on amend, submit and approval, and a reversal lifts it`() {
        val s = opened("sag-again")
        val posted = fx.submitted(s, before(s, FIRST))
        val pending = fx.submitted(s, before(s, FIRST.plusDays(1)))
        val draft = fx.create(s, before(s, FIRST.plusDays(2)))
        fx.approve(s, posted.id)

        val overlaps = PostingErrorCodes.APPROPRIATION_DECLARED_YEAR_OVERLAPS
        refused(overlaps) { fx.approve(s, pending.id) }
        refused(overlaps) { fx.submit(s, draft.id) }
        refused(overlaps) { amend(s, draft.id, draft.rowVersion, before(s, FIRST.plusDays(3))) }

        fx.reverse(s, posted.id)

        assertEquals(AppropriationStatus.POSTED, fx.approve(s, pending.id).appropriation.status)
    }

    @Test
    fun `two requests a day apart approved at once post once`() {
        val s = opened("sag-near-race")
        val first = fx.submitted(s, before(s, FIRST))
        val second = fx.submitted(s, before(s, FIRST.plusDays(1)))

        assertEquals(
            PostingErrorCodes.APPROPRIATION_DECLARED_YEAR_OVERLAPS,
            loserOfApprovals(s, first.id, second.id),
        )
    }

    @Test
    fun `year ends on the last day of February are consecutive, leap year or not`() {
        val s = opened("sag-leap")
        fx.approve(s, fx.submitted(s, before(s, LocalDate.of(LEAP_YEAR, 2, 29))).id)

        fx.approve(s, fx.submitted(s, before(s, LocalDate.of(LEAP_YEAR + 1, 2, 28))).id)
    }

    /** Takes `appropriation.view` from [actor], who keeps every other permission. */
    private fun denyView(
        s: AppropriationFixture.Scenario,
        actor: UUID,
    ) {
        dsl.execute(
            "INSERT INTO public.membership_permission (membership_id, permission_id, " +
                "organisation_id, effect, granted_at, created_at, updated_at) " +
                "SELECT m.id, p.id, m.organisation_id, 'DENY', NOW(), NOW(), NOW() " +
                "FROM public.user_organisation_membership m, public.permission p " +
                "WHERE m.organisation_id = ? AND m.user_id = ? " +
                "AND p.permission_code = 'appropriation.view'",
            s.organisationId,
            actor,
        )
    }

    /** A year past go-live's opening, its business date already in the next year. */
    private fun opened(label: String): AppropriationFixture.Scenario {
        val s = fx.tenant(label)
        fx.endYear(s)
        fx.openingAsOf(s, s.yearEnd)
        fx.bind(s, fx.publish("20"))
        return s
    }

    private fun declared(s: AppropriationFixture.Scenario) =
        Draft(source = SurplusSource.DECLARED, declared = "5000", yearEnd = s.yearEnd)

    private fun before(
        s: AppropriationFixture.Scenario,
        yearEnd: LocalDate,
    ) = fx.input(s, declared(s).copy(yearEnd = yearEnd))

    private fun amend(
        s: AppropriationFixture.Scenario,
        id: UUID,
        rowVersion: Long,
        input: AppropriationInput = fx.input(s),
    ) = fx.reversalFixture.atTenantLevel(s.tenant, s.maker) {
        fx.preparation.amend(fx.context(s, s.maker), id, input, rowVersion)
    }

    /**
     * Approves [first] and holds its transaction open until the approval of [second] is blocked
     * behind it; returns the code the second is refused with once the first commits.
     */
    private fun loserOfApprovals(
        s: AppropriationFixture.Scenario,
        first: UUID,
        second: UUID,
    ): String {
        val approved = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()
        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val winner =
                executor.submit {
                    fx.reversalFixture.atTenantLevel(s.tenant, s.checker) {
                        fx.postings.execute("Approving a surplus appropriation") {
                            fx.posting.approve(fx.context(s, s.checker), first, null)
                            holderPid.set(probe.currentBackendPid())
                            approved.countDown()
                            check(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                }
            check(approved.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val loser = executor.submit { fx.approve(s, second, actor = s.third) }
            probe.awaitBlockedBehind(holderPid.get())
            release.countDown()
            winner.get(WAIT_SECONDS, TimeUnit.SECONDS)
            val failure =
                assertFailsWith<ExecutionException> { loser.get(WAIT_SECONDS, TimeUnit.SECONDS) }
            (failure.cause as ApplicationException).code
        }
    }

    private fun refused(
        code: String,
        block: () -> Unit,
    ) {
        assertEquals(code, assertFailsWith<ApplicationException> { block() }.code)
    }

    private companion object {
        const val WAIT_SECONDS = 60L
        const val LEAP_YEAR = 2084

        /** A year end before the scenario's calendar, which starts in 2087. */
        val FIRST: LocalDate = LocalDate.of(2085, 6, 30)
    }
}
