package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The posting-rule window proof of #365 (RUL-01, #53), shown to **fail**: every posting lies inside
 * the window of the rule version it cites.
 *
 * The SQL is the text of `docs/operations/sql/posting-rule-version-window.sql`, read through
 * [JournalProofQueries], so what an operator runs is what this suite executes. A proof that has
 * only ever been run against a sound ledger cannot be told from one that always returns nothing,
 * so each scenario is a control that must come back empty and a plant that must come back as
 * exactly the planted rows.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleVersionWindowProofIntegrationTests(
    rules: PostingRuleService,
    private val dsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val schema = JournalSchemaFixture(dsl)
    private val fx =
        PostingRuleFixture(
            dsl,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            schema,
        )
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `a sound ledger returns nothing and each planted defect is returned`() {
        val tenant = fx.provisionTenant("window-proof")
        val today = tenant.businessDate
        val first =
            fx.activate(tenant, fx.draftVersion(tenant, from = today.minusDays(60)))
        // A successor taking effect tomorrow closes the first window on the business date.
        val second = fx.activate(tenant, fx.draftVersion(tenant, from = today.plusDays(1)))
        val draft = fx.draftVersion(tenant, from = today.plusDays(10))
        assertEquals(today, fx.version(tenant, first.id).effectiveTo)

        val inside = posting(tenant, first.id, today.minusDays(10))
        val lastDay = posting(tenant, first.id, today)
        posting(tenant, second.id, today.plusDays(1), businessDate = today.plusDays(1))
        posting(tenant, null, today.minusDays(3)) // a reversal or manual journal cites no version
        posting(tenant, first.id, today.minusDays(2), status = "PENDING", postedAt = false)
        assertEquals(
            emptyList(),
            window(tenant, today.minusDays(100), today.plusDays(20)),
            "the control is a ledger with postings on both sides of a closed window",
        )

        val tooEarly = posting(tenant, first.id, today.minusDays(61))
        val tooLate = posting(tenant, first.id, today.plusDays(1), businessDate = today.plusDays(1))
        val unapproved = posting(tenant, draft.id, today.minusDays(1))

        val rows = window(tenant, today.minusDays(100), today.plusDays(20))
        assertEquals(
            setOf(tooEarly, tooLate, unapproved),
            rows.map { it["posting_request_id"] as UUID }.toSet(),
            "exactly the planted postings, not the sound ones: ${setOf(inside, lastDay)}",
        )
        val byId = rows.associateBy { it["posting_request_id"] as UUID }
        assertEquals(first.id, byId.getValue(tooEarly)["posting_rule_version_id"])
        assertEquals(today.minusDays(60), (byId.getValue(tooEarly)["effective_from"]).toLocalDate())
        assertEquals(today, (byId.getValue(tooLate)["effective_to"]).toLocalDate())
        assertEquals("DRAFT", byId.getValue(unapproved)["version_status"])
        assertEquals(
            listOf(tooEarly),
            window(tenant, today.minusDays(100), today.minusDays(50)).map {
                it["posting_request_id"]
            },
            "the date window bounds the proof",
        )
    }

    /**
     * What approving a retroactive successor used to do (RUL-01): the head's window was closed a
     * month back, so a posting made under it two days ago no longer lay inside the version it
     * cites. Produced here by the same `UPDATE` the old approval issued, the proof reports it.
     */
    @Test
    fun `closing a window past a date already posted is what the proof reports`() {
        val tenant = fx.provisionTenant("window-proof-retroactive")
        val today = tenant.businessDate
        val head = fx.activate(tenant, fx.draftVersion(tenant, from = today.minusDays(60)))
        val settled = posting(tenant, head.id, today.minusDays(40))
        val rewritten = posting(tenant, head.id, today.minusDays(5))
        assertEquals(emptyList(), window(tenant, today.minusDays(60), today))

        dsl
            .update(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.STATUS, PostingRuleVersionStatus.SUPERSEDED.name)
            .set(POSTING_RULE_VERSION.EFFECTIVE_TO, today.minusDays(30))
            .where(POSTING_RULE_VERSION.ID.eq(head.id))
            .execute()

        assertEquals(
            listOf(rewritten),
            window(tenant, today.minusDays(60), today).map { it["posting_request_id"] },
            "only the posting after the new cutoff, not the one the closed window still covers: " +
                "$settled",
        )
    }

    private fun window(
        tenant: PostingRuleFixture.Tenant,
        from: LocalDate,
        to: LocalDate,
    ) = proofs.postingRuleVersionWindow(tenant.organisationId, from, to)

    @Suppress("LongParameterList")
    private fun posting(
        tenant: PostingRuleFixture.Tenant,
        versionId: UUID?,
        postingDate: LocalDate,
        businessDate: LocalDate = tenant.businessDate,
        status: String = "POSTED",
        postedAt: Boolean = status == "POSTED",
    ): UUID =
        schema.insertPostingRequest(
            tenant.organisationId,
            status = status,
            postedAt = postedAt,
            postingDate = postingDate,
            businessDate = businessDate,
            postingRuleVersionId = versionId,
        )

    private fun Any?.toLocalDate(): LocalDate =
        when (this) {
            is LocalDate -> this
            is java.sql.Date -> toLocalDate()
            else -> error("not a date: $this")
        }
}
