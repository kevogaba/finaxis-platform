package com.finaxis.platform.segregation

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.segregation.engine.TenantDataDigest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationContext

/**
 * The foreign-data set covers tenant B's data, not only its seeded resources (#514, decision L,
 * oracle 2; Part 0 review item 4): the identifiers of B's rows in every digested table are in it,
 * including the rows no seeded resource kind names, and A's set shares none with B's.
 */
@SegregationTest
class TenantDataDigestTests(
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
) {
    private val tenants by lazy {
        SegregationSeeder(
            SeedingServices.of(context),
            database,
        ).tenants()
    }
    private val digest by lazy { TenantDataDigest(database.ownerDsl) }

    @Test
    fun `B's expense account, a journal line and a posting request are foreign identifiers`() {
        val b = tenants.b
        val identifiers = digest.identifiersOf(b.organisationId)

        val expense = checkNotNull(b.values["expense_account_id"])
        val journalLine =
            checkNotNull(
                database.ownerDsl
                    .select(JOURNAL_LINE.ID)
                    .from(JOURNAL_LINE)
                    .where(JOURNAL_LINE.ORGANISATION_ID.eq(b.organisationId))
                    .limit(1)
                    .fetchOne(JOURNAL_LINE.ID),
            ).toString()
        val postingRequest =
            checkNotNull(
                database.ownerDsl
                    .select(POSTING_REQUEST.ID)
                    .from(POSTING_REQUEST)
                    .where(POSTING_REQUEST.ORGANISATION_ID.eq(b.organisationId))
                    .limit(1)
                    .fetchOne(POSTING_REQUEST.ID),
            ).toString()

        assertThat(identifiers).contains(expense, journalLine, postingRequest)
    }

    @Test
    fun `the two tenants' identifiers are disjoint`() {
        val a = digest.identifiersOf(tenants.a.organisationId)
        val b = digest.identifiersOf(tenants.b.organisationId)

        assertThat(a intersect b).isEmpty()
    }
}
