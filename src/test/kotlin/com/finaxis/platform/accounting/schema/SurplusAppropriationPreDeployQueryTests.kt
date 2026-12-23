package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_LEG
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The runbook's pre-deploy query (`docs/operations/sql`, #524), run as written against planted
 * rows: what it must list, and what it must leave out.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SurplusAppropriationPreDeployQueryTests(
    private val dsl: DSLContext,
    private val jdbcTemplate: JdbcTemplate,
) {
    private val journals = JournalSchemaFixture(dsl)

    @Test
    fun `it lists live rule versions and unposted journals on retained earnings only`() {
        val tenant = journals.createTenant("appropriation-pre-deploy")
        val retained = journals.insertAccount(tenant.organisationId, "3100", "EQUITY")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "RETAINED_EARNINGS")
            .where(GL_ACCOUNT.ID.eq(retained))
            .execute()
        val listed =
            listOf("DRAFT", "PENDING_APPROVAL", "ACTIVE", "SUPERSEDED", "RETIRED")
                .map { rule(tenant.organisationId, it, retained) } +
                listOf("DRAFT", "PENDING_APPROVAL")
                    .map { journal(tenant.organisationId, it, retained) }
        rule(tenant.organisationId, "CANCELLED", retained)
        rule(tenant.organisationId, "ACTIVE", tenant.debitAccountId)
        journal(tenant.organisationId, "CANCELLED", retained)
        journal(tenant.organisationId, "DRAFT", tenant.debitAccountId)

        val found =
            jdbcTemplate
                .queryForList(query())
                .filter { it["organisation_id"] == tenant.organisationId }
                .map { it["id"] as UUID }

        assertEquals(listed.toSet(), found.toSet())
    }

    private fun query(): String =
        File("docs/operations/sql/surplus-appropriation-pre-deploy.sql")
            .readText()
            .lineSequence()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
            .trimEnd()
            .removeSuffix(";")

    private fun rule(
        organisationId: UUID,
        status: String,
        accountId: UUID,
    ): UUID {
        val code = "R-${uuidV7()}"
        val ruleId =
            dsl
                .insertInto(POSTING_RULE)
                .set(POSTING_RULE.ORGANISATION_ID, organisationId)
                .set(POSTING_RULE.RULE_CODE, code)
                .set(POSTING_RULE.RULE_NAME, code)
                .set(POSTING_RULE.EVENT_CODE, "E" + code.takeLast(EVENT_SUFFIX).uppercase())
                .set(POSTING_RULE.CREATED_AT, OffsetDateTime.now())
                .set(POSTING_RULE.UPDATED_AT, OffsetDateTime.now())
                .returning(POSTING_RULE.ID)
                .fetchOne()!!
                .id!!
        val versionId =
            dsl
                .insertInto(POSTING_RULE_VERSION)
                .set(POSTING_RULE_VERSION.ORGANISATION_ID, organisationId)
                .set(POSTING_RULE_VERSION.POSTING_RULE_ID, ruleId)
                .set(POSTING_RULE_VERSION.VERSION_NUMBER, 1)
                .set(POSTING_RULE_VERSION.STATUS, status)
                .set(POSTING_RULE_VERSION.EFFECTIVE_FROM, FROM)
                .set(
                    POSTING_RULE_VERSION.EFFECTIVE_TO,
                    FROM.takeIf { status == "SUPERSEDED" || status == "RETIRED" },
                ).set(POSTING_RULE_VERSION.CREATED_AT, OffsetDateTime.now())
                .set(POSTING_RULE_VERSION.UPDATED_AT, OffsetDateTime.now())
                .returning(POSTING_RULE_VERSION.ID)
                .fetchOne()!!
                .id!!
        dsl
            .insertInto(POSTING_RULE_LEG)
            .set(POSTING_RULE_LEG.ORGANISATION_ID, organisationId)
            .set(POSTING_RULE_LEG.POSTING_RULE_VERSION_ID, versionId)
            .set(POSTING_RULE_LEG.LEG_NUMBER, 1)
            .set(POSTING_RULE_LEG.DIRECTION, "DEBIT")
            .set(POSTING_RULE_LEG.ACCOUNT_RESOLUTION, "FIXED_ACCOUNT")
            .set(POSTING_RULE_LEG.GL_ACCOUNT_ID, accountId)
            .set(POSTING_RULE_LEG.AMOUNT_SOURCE, "PRINCIPAL")
            .set(POSTING_RULE_LEG.AMOUNT_PERCENTAGE, BigDecimal("100"))
            .set(POSTING_RULE_LEG.CREATED_AT, OffsetDateTime.now())
            .set(POSTING_RULE_LEG.UPDATED_AT, OffsetDateTime.now())
            .execute()
        return versionId
    }

    private fun journal(
        organisationId: UUID,
        status: String,
        accountId: UUID,
    ): UUID {
        val id =
            dsl
                .insertInto(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.ORGANISATION_ID, organisationId)
                .set(MANUAL_JOURNAL.TITLE, "Adjustment")
                .set(MANUAL_JOURNAL.NARRATIVE, "Planted")
                .set(MANUAL_JOURNAL.STATUS, status)
                .set(MANUAL_JOURNAL.CREATED_AT, OffsetDateTime.now())
                .set(MANUAL_JOURNAL.UPDATED_AT, OffsetDateTime.now())
                .returning(MANUAL_JOURNAL.ID)
                .fetchOne()!!
                .id!!
        dsl
            .insertInto(MANUAL_JOURNAL_LINE)
            .set(MANUAL_JOURNAL_LINE.ORGANISATION_ID, organisationId)
            .set(MANUAL_JOURNAL_LINE.MANUAL_JOURNAL_ID, id)
            .set(MANUAL_JOURNAL_LINE.LINE_NUMBER, 1)
            .set(MANUAL_JOURNAL_LINE.GL_ACCOUNT_ID, accountId)
            .set(MANUAL_JOURNAL_LINE.DIRECTION, "DEBIT")
            .set(MANUAL_JOURNAL_LINE.AMOUNT, BigDecimal("1"))
            .set(MANUAL_JOURNAL_LINE.CURRENCY_CODE, "KES")
            .set(MANUAL_JOURNAL_LINE.CREATED_AT, OffsetDateTime.now())
            .set(MANUAL_JOURNAL_LINE.UPDATED_AT, OffsetDateTime.now())
            .execute()
        return id
    }

    private companion object {
        val FROM: LocalDate = LocalDate.of(2026, 1, 1)
        const val EVENT_SUFFIX = 12
    }
}
