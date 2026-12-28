package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose.DIVIDEND
import com.finaxis.platform.accounting.application.appropriation.AppropriationFixture.Draft
import com.finaxis.platform.accounting.application.appropriation.AppropriationFixture.Scenario
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The members' dividend in a surplus appropriation (#559, ADR 0064 S6). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppropriationDividendIntegrationTests(
    private val dsl: DSLContext,
    private val dividends: AppropriatedFunds,
    database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
    context: ApplicationContext,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val fx = AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context)

    @Test
    fun `money is set aside for a dividend once the appropriation is posted`() {
        val s = fx.closedYear("sa-dividend")
        val submitted = fx.submitted(s, withDividend(s))
        val ids = setOf(submitted.id)
        assertEquals(AppropriationLineKind.DIVIDEND, submitted.lines.last().kind)
        assertEquals(emptyMap(), dividends.find(s.organisationId, ids, DIVIDEND), "not posted yet")

        fx.approve(s, submitted.id)

        val found = dividends.find(s.organisationId, ids, DIVIDEND).values.single()
        assertEquals(s.yearEnd, found.yearEndDate)
        assertEquals(s.general, found.glAccountId)
        assertEquals("KES", found.currencyCode)
        assertEquals(0, BigDecimal("500").compareTo(found.amount))
        assertEquals(emptyMap(), dividends.find(uuidV7(), ids, DIVIDEND), "another tenant")
    }

    @Test
    fun `the money goes to an equity account a transfer may take`() {
        val s = fx.closedYear("sa-dividend-account")

        listOf(s.expense, s.statutory).forEach { account ->
            val failure =
                assertFailsWith<ApplicationException> { fx.create(s, withDividend(s, account)) }
            assertEquals(PostingErrorCodes.APPROPRIATION_LINES_INVALID, failure.code)
        }
    }

    @Test
    fun `an appropriation a dividend rests on is not reversed`() {
        val s = fx.closedYear("sa-dividend-reverse")
        val posted = fx.submitted(s, withDividend(s)).also { fx.approve(s, it.id) }
        val declaration = declare(s, posted.id)

        val failure = assertFailsWith<ApplicationException> { fx.reverse(s, posted.id) }
        assertEquals(PostingErrorCodes.APPROPRIATION_HAS_DIVIDEND, failure.code)

        dsl
            .update(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.STATUS, "CANCELLED")
            .where(DIVIDEND_DECLARATION.ID.eq(declaration))
            .execute()
        val reversed = fx.reverse(s, posted.id).appropriation
        assertEquals(AppropriationStatus.REVERSED, reversed.status)
    }

    @Test
    fun `a reversal that began before the dividend was declared still sees it`() {
        val s = fx.closedYear("sa-dividend-race")
        val posted = fx.submitted(s, withDividend(s)).also { fx.approve(s, it.id) }
        var attempts = 0

        val failure =
            assertFailsWith<ApplicationException> {
                fx.reversalFixture.atTenantLevel(s.tenant, s.third) {
                    fx.postings.execute("Reversing a surplus appropriation") {
                        // The first statement fixes the snapshot; the dividend commits after it.
                        dsl.fetchCount(DIVIDEND_DECLARATION)
                        if (attempts++ == 0) onAnotherConnection { claimAndDeclare(s, posted.id) }
                        fx.posting.reverse(fx.context(s, s.third), posted.id, "Wrong year", null)
                    }
                }
            }

        assertEquals(PostingErrorCodes.APPROPRIATION_HAS_DIVIDEND, failure.code)
        assertEquals(2, attempts, "the first attempt is retried on a fresh snapshot")
    }

    private fun claimAndDeclare(
        s: Scenario,
        appropriation: UUID,
    ) = transactions.execute {
        checkNotNull(dividends.claim(s.organisationId, appropriation, DIVIDEND))
        declare(s, appropriation)
    }

    private fun onAnotherConnection(work: () -> Unit) =
        CompletableFuture.runAsync(work).get(WAIT_SECONDS, TimeUnit.SECONDS)

    private fun withDividend(
        s: Scenario,
        account: UUID = s.general,
    ) = fx
        .input(s, Draft(transfer = null))
        .copy(dividend = AppropriationTransfer(account, BigDecimal("500")))

    /** A draft dividend of [appropriation], as a row: the shares module is not under test. */
    private fun declare(
        s: Scenario,
        appropriation: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.ORGANISATION_ID, s.organisationId)
            .set(DIVIDEND_DECLARATION.APPROPRIATION_ID, appropriation)
            .set(DIVIDEND_DECLARATION.BASIS, "YEAR_END_BALANCE")
            .set(DIVIDEND_DECLARATION.ELIGIBILITY, "HOLDER_AT_YEAR_END")
            .set(DIVIDEND_DECLARATION.REQUESTED_RUN, 1)
            .set(DIVIDEND_DECLARATION.BYLAW_VERSION_ID, uuidV7())
            .set(DIVIDEND_DECLARATION.STATUS, "DRAFT")
            .set(DIVIDEND_DECLARATION.CREATED_AT, now)
            .set(DIVIDEND_DECLARATION.CREATED_BY, s.maker)
            .set(DIVIDEND_DECLARATION.UPDATED_AT, now)
            .returning(DIVIDEND_DECLARATION.ID)
            .fetchSingle()
            .id!!
    }

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}
