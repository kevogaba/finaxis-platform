package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessProof
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessStore
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The projection-freshness aggregate against PostgreSQL (#451): the sweep's jOOQ statement and the
 * operator file `docs/operations/sql/projection-freshness.sql` agree on which tenants are behind
 * and by how much, and a quiet tenant, a tenant that has only today's journals and one whose
 * projection is current are not.
 *
 * The context's database is shared with other suites, so whole-population numbers are lower
 * bounds; exactness is asserted over this test's own tenants through the operator file.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ProjectionFreshnessIntegrationTests(
    private val dsl: DSLContext,
    private val store: ProjectionFreshnessStore,
    private val proof: ProjectionFreshnessProof,
    jdbcTemplate: JdbcTemplate,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val operator = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `the sweep's aggregate and the operator file agree on the tenants that are behind`() {
        val tenants = plantTenants()

        val behind1 = operator.projectionFreshness(1).lagByOwnTenant(tenants)
        assertEquals(
            mapOf(tenants.behind to 8L, tenants.neverBuilt to 5L),
            behind1,
            "behind by more than one day: a missed build and a never-built projection",
        )
        assertEquals(
            mapOf(tenants.behind to 8L, tenants.neverBuilt to 5L, tenants.oneDay to 1L),
            operator.projectionFreshness(0).lagByOwnTenant(tenants),
            "a bound of zero counts the day just left",
        )

        val one = store.measure(1)
        val zero = store.measure(0)
        assertTrue(one.organisations >= 6, "$one: every tenant with a business date is measured")
        assertTrue(one.lagging >= 2, "$one")
        assertTrue(one.maxLagDays >= 8, "$one")
        assertTrue(zero.lagging > one.lagging, "a smaller bound counts at least the one-day tenant")
        assertEquals(one, proof.measure(), "the proof is the store with the configured bound")
    }

    @Test
    fun `a tenant with a business date and no journals is measured and is not behind`() {
        val before = store.measure(0)
        val quiet = fixture.createTenant("freshness-empty")
        setBusinessDate(quiet, CURRENT)

        val after = store.measure(0)

        assertEquals(before.organisations + 1, after.organisations, "it is measured")
        assertEquals(before.lagging, after.lagging, "and it is not behind")
    }

    @Test
    fun `a cold repair of one account is not read as a completed tenant build`() {
        val cold =
            tenant("freshness-cold", journalDays = listOf(1), watermark = 1, completeBuild = false)

        val aggregate = store.measure(0)
        val named = operator.projectionFreshness(0)

        assertTrue(aggregate.lagging >= 1, "$aggregate: the unprojected account makes it behind")
        assertEquals(
            9L,
            named
                .filter { it["organisation_id"] == cold }
                .map { (it["lag_days"] as Number).toLong() }
                .single(),
            "the operator file names it with the same lag",
        )
    }

    // ---- helpers --------------------------------------------------------------------------------

    private data class Planted(
        val current: UUID,
        val behind: UUID,
        val neverBuilt: UUID,
        val quiet: UUID,
        val todayOnly: UUID,
        val oneDay: UUID,
    ) {
        fun all() = setOf(current, behind, neverBuilt, quiet, todayOnly, oneDay)
    }

    /**
     * Six tenants whose business date is [CURRENT]: one projected through its last journal, one
     * whose build missed a settled day, one whose projection was never built, one quiet since its
     * watermark, one with only today's journal and one a single day behind.
     */
    private fun plantTenants(): Planted {
        val current = tenant("freshness-current", journalDays = listOf(1), watermark = 9)
        val behind = tenant("freshness-behind", journalDays = listOf(1, 2), watermark = 1)
        val neverBuilt = tenant("freshness-never", journalDays = listOf(5), watermark = null)
        val quiet = tenant("freshness-quiet", journalDays = listOf(1), watermark = 1)
        val todayOnly = tenant("freshness-today", journalDays = listOf(10), watermark = 0)
        val oneDay = tenant("freshness-one-day", journalDays = listOf(9), watermark = 1)
        return Planted(current, behind, neverBuilt, quiet, todayOnly, oneDay)
    }

    /**
     * A tenant on [CURRENT] with a journal recorded on each of `PERIOD_DAY + days` and, when
     * [watermark] is not null, one projection row built for `PERIOD_DAY + watermark`.
     */
    private fun tenant(
        label: String,
        journalDays: List<Int>,
        watermark: Int?,
        completeBuild: Boolean = true,
    ): UUID {
        val tenant = fixture.createTenant(label)
        setBusinessDate(tenant, CURRENT)
        journalDays.forEach { recordJournal(tenant, PERIOD_DAY.plusDays(it.toLong())) }
        if (watermark != null) {
            val builtFor = PERIOD_DAY.plusDays(watermark.toLong())
            insertProjectionRow(tenant, builtFor)
            if (completeBuild) {
                insertProjectionRow(tenant, builtFor, tenant.creditAccountId)
            }
        }
        return tenant.organisationId
    }

    private fun recordJournal(
        tenant: Tenant,
        businessDate: LocalDate,
    ) {
        fixture.inTransaction { journal ->
            val id =
                journal.insertJournalEntry(
                    tenant,
                    businessDate = businessDate,
                    postingDate = PERIOD_DAY,
                )
            journal.insertBalancedLines(tenant, id)
        }
    }

    private fun insertProjectionRow(
        tenant: Tenant,
        builtFor: LocalDate,
        accountId: UUID = tenant.debitAccountId,
    ) {
        dsl
            .insertInto(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID, tenant.organisationId)
            .set(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID, accountId)
            .set(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID, tenant.branchId)
            .set(GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE, "KES")
            .set(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE, PERIOD_DAY)
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL, BigDecimal.ZERO)
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL, BigDecimal.TEN)
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL, BigDecimal.ZERO)
            .set(GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE, "KES")
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY, BigDecimal.ZERO)
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY, BigDecimal.TEN)
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY, BigDecimal.ZERO)
            .set(GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT, 1)
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_FOR_BUSINESS_DATE, builtFor)
            .execute()
    }

    private fun setBusinessDate(
        tenant: Tenant,
        date: LocalDate,
    ) {
        dsl
            .insertInto(BUSINESS_DATE)
            .set(BUSINESS_DATE.ORGANISATION_ID, tenant.organisationId)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .onConflict(BUSINESS_DATE.ORGANISATION_ID)
            .doUpdate()
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .execute()
    }

    /** The operator rows of this test's own tenants, as tenant to lag in days. */
    private fun List<Map<String, Any?>>.lagByOwnTenant(own: Planted): Map<UUID, Long> =
        filter { it["organisation_id"] in own.all() }
            .associate { (it["organisation_id"] as UUID) to (it["lag_days"] as Number).toLong() }

    private companion object {
        /** Ten days after the fixture's period day, within the same fiscal year. */
        val CURRENT: LocalDate = PERIOD_DAY.plusDays(10)
    }
}
