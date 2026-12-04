package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE_REBUILD
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_REVISION
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * What PostgreSQL enforces about the two `V43` tables (#387), proved by constraint name against
 * PostgreSQL, through the application role: every rule is stated in
 * `docs/database/accounting-erd.md` under the issue #387 column definitions.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OperatorEvidenceSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a rebuild's reason is mandatory, bounded and never blank`() {
        val tenant = fixture.createTenant("rebuild-evidence-reason")

        insertRebuild(tenant, reason = "R".repeat(500))
        listOf("", "   ", "\t\n", "R".repeat(501)).forEach { reason ->
            assertViolates("chk_gl_account_daily_balance_rebuild_reason") {
                insertRebuild(tenant, reason = reason)
            }
        }
        assertViolates("chk_gl_account_daily_balance_rebuild_series") {
            insertRebuild(tenant, seriesRebuilt = -1)
        }
    }

    @Test
    fun `a rebuild names an account and a branch of its own tenant`() {
        val tenant = fixture.createTenant("rebuild-evidence-tenant")
        val other = fixture.createTenant("rebuild-evidence-other")

        insertRebuild(tenant, branchId = tenant.branchId)
        assertViolates("fk_gl_account_daily_balance_rebuild_account") {
            insertRebuild(tenant, accountId = other.debitAccountId)
        }
        assertViolates("fk_gl_account_daily_balance_rebuild_branch") {
            insertRebuild(tenant, branchId = other.branchId)
        }
    }

    @Test
    fun `a revision is numbered once per draft, and its lines agree with their count`() {
        val tenant = fixture.createTenant("revision-number")
        val draft = insertDraft(tenant.organisationId)

        insertRevision(tenant, draft, revisionNumber = 1)
        insertRevision(tenant, draft, revisionNumber = 2, lines = "[]", lineCount = 0)
        assertViolates("uq_manual_journal_revision_number") {
            insertRevision(tenant, draft, revisionNumber = 1)
        }
        assertViolates("chk_manual_journal_revision_number") {
            insertRevision(tenant, draft, revisionNumber = 0)
        }
        assertViolates("chk_manual_journal_revision_replaced_version") {
            insertRevision(tenant, draft, revisionNumber = 3, replacedRowVersion = -1)
        }
        assertViolates("chk_manual_journal_revision_lines") {
            insertRevision(tenant, draft, revisionNumber = 3, lineCount = 2)
        }
        assertViolates("chk_manual_journal_revision_lines") {
            insertRevision(tenant, draft, revisionNumber = 3, lines = "{}", lineCount = 0)
        }
    }

    @Test
    fun `a revision's prose is bounded as the draft's is`() {
        val tenant = fixture.createTenant("revision-prose")
        val draft = insertDraft(tenant.organisationId)

        insertRevision(
            tenant,
            draft,
            revisionNumber = 1,
            title = "T".repeat(200),
            narrative = "N".repeat(500),
            externalReference = "R".repeat(100),
        )
        assertViolates("chk_manual_journal_revision_title") {
            insertRevision(tenant, draft, revisionNumber = 2, title = "")
        }
        assertViolates("chk_manual_journal_revision_narrative") {
            insertRevision(tenant, draft, revisionNumber = 2, narrative = "N".repeat(501))
        }
        listOf("", " \t", "R".repeat(101)).forEach { reference ->
            assertViolates("chk_manual_journal_revision_external_reference") {
                insertRevision(tenant, draft, revisionNumber = 2, externalReference = reference)
            }
        }
    }

    @Test
    fun `a revision belongs to a draft and a branch of its own tenant`() {
        val tenant = fixture.createTenant("revision-tenant")
        val other = fixture.createTenant("revision-other")
        val draft = insertDraft(tenant.organisationId)
        val theirs = insertDraft(other.organisationId)

        assertViolates("fk_manual_journal_revision_journal") {
            insertRevision(tenant, theirs, revisionNumber = 1)
        }
        assertViolates("fk_manual_journal_revision_branch") {
            insertRevision(tenant, draft, revisionNumber = 1, branchId = other.branchId)
        }
    }

    @Test
    fun `the application role can neither rewrite nor delete the evidence`() {
        val tenant = fixture.createTenant("evidence-append-only")
        val draft = insertDraft(tenant.organisationId)
        insertRebuild(tenant)
        insertRevision(tenant, draft, revisionNumber = 1)

        assertPrivilegeRefused("rewriting a rebuild's reason") {
            dsl
                .update(GL_ACCOUNT_DAILY_BALANCE_REBUILD)
                .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.REASON, "rewritten")
                .execute()
        }
        assertPrivilegeRefused("deleting rebuild evidence") {
            dsl.deleteFrom(GL_ACCOUNT_DAILY_BALANCE_REBUILD).execute()
        }
        assertPrivilegeRefused("rewriting a revision") {
            dsl
                .update(MANUAL_JOURNAL_REVISION)
                .set(MANUAL_JOURNAL_REVISION.TITLE, "rewritten")
                .execute()
        }
        assertPrivilegeRefused("deleting a revision") {
            dsl.deleteFrom(MANUAL_JOURNAL_REVISION).execute()
        }
    }

    @Suppress("LongParameterList")
    private fun insertRebuild(
        tenant: JournalSchemaFixture.Tenant,
        reason: String = "Repair after the drift proof",
        seriesRebuilt: Int = 1,
        accountId: UUID = tenant.debitAccountId,
        branchId: UUID? = null,
    ) {
        dsl
            .insertInto(GL_ACCOUNT_DAILY_BALANCE_REBUILD)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID, tenant.organisationId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.GL_ACCOUNT_ID, accountId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.BRANCH_ID, branchId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.FROM_DATE, DAY)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.REASON, reason)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.SERIES_REBUILT, seriesRebuilt)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.BUILT_FOR_BUSINESS_DATE, DAY)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_BY, tenant.organisationId)
            .execute()
    }

    private fun insertDraft(organisationId: UUID): UUID =
        dsl
            .insertInto(MANUAL_JOURNAL)
            .set(MANUAL_JOURNAL.ORGANISATION_ID, organisationId)
            .set(MANUAL_JOURNAL.TITLE, "Adjustment")
            .set(MANUAL_JOURNAL.NARRATIVE, "Correct a mis-posting")
            .set(MANUAL_JOURNAL.STATUS, "DRAFT")
            .set(MANUAL_JOURNAL.CREATED_AT, OffsetDateTime.now())
            .set(MANUAL_JOURNAL.UPDATED_AT, OffsetDateTime.now())
            .returning(MANUAL_JOURNAL.ID)
            .fetchOne()!!
            .id!!

    @Suppress("LongParameterList")
    private fun insertRevision(
        tenant: JournalSchemaFixture.Tenant,
        draft: UUID,
        revisionNumber: Int,
        replacedRowVersion: Long = 0,
        title: String = "Adjustment",
        narrative: String = "Correct a mis-posting",
        externalReference: String? = null,
        branchId: UUID? = null,
        lines: String = """[{"lineNumber": 1}]""",
        lineCount: Int = 1,
    ) {
        dsl
            .insertInto(MANUAL_JOURNAL_REVISION)
            .set(MANUAL_JOURNAL_REVISION.ORGANISATION_ID, tenant.organisationId)
            .set(MANUAL_JOURNAL_REVISION.MANUAL_JOURNAL_ID, draft)
            .set(MANUAL_JOURNAL_REVISION.REVISION_NUMBER, revisionNumber)
            .set(MANUAL_JOURNAL_REVISION.REPLACED_ROW_VERSION, replacedRowVersion)
            .set(MANUAL_JOURNAL_REVISION.TITLE, title)
            .set(MANUAL_JOURNAL_REVISION.NARRATIVE, narrative)
            .set(MANUAL_JOURNAL_REVISION.EXTERNAL_REFERENCE, externalReference)
            .set(MANUAL_JOURNAL_REVISION.BRANCH_ID, branchId)
            .set(MANUAL_JOURNAL_REVISION.LINE_COUNT, lineCount)
            .set(MANUAL_JOURNAL_REVISION.LINES_JSONB, JSONB.jsonb(lines))
            .set(MANUAL_JOURNAL_REVISION.CREATED_AT, OffsetDateTime.now())
            .set(MANUAL_JOURNAL_REVISION.CREATED_BY, tenant.organisationId)
            .execute()
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 8, 10)
    }
}
