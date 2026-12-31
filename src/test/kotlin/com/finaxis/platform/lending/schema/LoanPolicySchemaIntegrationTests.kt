package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.ApprovalPolicyRecord
import com.finaxis.platform.jooq.tables.records.ApprovalPolicyStageRecord
import com.finaxis.platform.jooq.tables.records.CoreCapitalFigureRecord
import com.finaxis.platform.jooq.tables.records.LoanInsiderRecord
import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY
import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY_STAGE
import com.finaxis.platform.jooq.tables.references.CORE_CAPITAL_FIGURE
import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.lending.LendingFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What `V138` adds (#606; ERD "Policies and set-up"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanPolicySchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LendingFixture(context, dsl, database)

    private inner class Setting {
        val tenant = fixture.tenant()
        val member = fixture.member(tenant)

        fun policy(change: ApprovalPolicyRecord.() -> Unit = {}): ApprovalPolicyRecord =
            dsl.newRecord(APPROVAL_POLICY).apply {
                organisationId = tenant.id
                code = "STANDARD"
                name = "Standard"
                versionNumber = 1
                status = "PENDING"
                effectiveFrom = tenant.today
                proposedBy = tenant.maker
                proposedAt = OffsetDateTime.now()
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }

        fun approved(change: ApprovalPolicyRecord.() -> Unit = {}): ApprovalPolicyRecord =
            policy {
                status = "APPROVED"
                decidedBy = tenant.checker
                decidedAt = OffsetDateTime.now()
                change()
            }

        fun stage(
            policy: ApprovalPolicyRecord,
            change: ApprovalPolicyStageRecord.() -> Unit = {},
        ): ApprovalPolicyStageRecord =
            dsl.newRecord(APPROVAL_POLICY_STAGE).apply {
                organisationId = tenant.id
                approvalPolicyId = policy.id
                sequence = 1
                stageType = "BOARD"
                bandFrom = BigDecimal.ZERO
                flags = emptyArray()
                scope = "TENANT"
                quorum = 1
                rejectionRule = "ANY_REJECTS"
                usesAuthorityLimit = false
                mayOverrideAppraisal = false
                createdAt = OffsetDateTime.now()
                change()
                insert()
            }

        fun insider(change: LoanInsiderRecord.() -> Unit = {}): LoanInsiderRecord =
            dsl.newRecord(LOAN_INSIDER).apply {
                organisationId = tenant.id
                memberId = member
                capacity = "BOARD"
                effectiveFrom = tenant.today
                status = "APPROVED"
                proposedBy = tenant.maker
                proposedAt = OffsetDateTime.now()
                decidedBy = tenant.checker
                decidedAt = OffsetDateTime.now()
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }

        fun figure(change: CoreCapitalFigureRecord.() -> Unit = {}): CoreCapitalFigureRecord =
            dsl.newRecord(CORE_CAPITAL_FIGURE).apply {
                organisationId = tenant.id
                asOf = tenant.today
                amount = BigDecimal.TEN
                sourceNote = "Audited accounts"
                status = "PENDING"
                proposedBy = tenant.maker
                proposedAt = OffsetDateTime.now()
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }
    }

    @Test
    fun `versions of one policy never overlap, and their decision is whole`() {
        val at = Setting()
        assertRefused("chk_approval_policy_code") { at.policy { code = "standard" } }
        assertRefused("chk_approval_policy_name") { at.policy { name = " " } }
        assertRefused("chk_approval_policy_decision") { at.policy { decidedBy = at.tenant.maker } }
        assertRefused("chk_approval_policy_self_approved") {
            at.approved { decidedBy = at.tenant.maker }
        }
        assertRefused("chk_approval_policy_superseded_closed") {
            at.approved { status = "SUPERSEDED" }
        }
        assertRefused("chk_approval_policy_decision_reason") {
            at.approved { status = "REJECTED" }
        }
        at.approved()
        assertRefused("uq_approval_policy_version") { at.policy() }
        assertRefused("ex_approval_policy_no_overlap") {
            at.approved {
                versionNumber = 2
                effectiveFrom = at.tenant.today.plusDays(1)
            }
        }
        at.approved { code = "OTHER" }
        at.policy { versionNumber = 2 }
        assertRefused("uq_approval_policy_pending") { at.policy { versionNumber = 3 } }
    }

    @Test
    fun `a stage states a band, a quorum and who may override`() {
        val at = Setting()
        val policy = at.policy()
        assertRefused("chk_approval_policy_stage_band") {
            at.stage(policy) { bandTo = BigDecimal.ZERO }
        }
        assertRefused("chk_approval_policy_stage_flags") {
            at.stage(policy) { flags = arrayOf("RICH") }
        }
        assertRefused("chk_approval_policy_stage_quorum") { at.stage(policy) { quorum = 0 } }
        assertRefused("chk_approval_policy_stage_limit") {
            at.stage(policy) { stageType = "APPROVAL" }
        }
        assertRefused("chk_approval_policy_stage_override") {
            at.stage(policy) {
                stageType = "RECOMMENDATION"
                mayOverrideAppraisal = true
            }
        }
        at.stage(policy) { flags = arrayOf("INSIDER", "TOP_UP") }
        assertRefused("fk_approval_policy_stage_policy") { Setting().stage(policy) }
    }

    @Test
    fun `an insider is a member of the tenant, once for each office`() {
        val at = Setting()
        assertRefused("fk_loan_insider_member") { at.insider { memberId = uuidV7() } }
        assertRefused("chk_loan_insider_related") { at.insider { capacity = "RELATED" } }
        assertRefused("chk_loan_insider_related") { at.insider { relationship = "SPOUSE" } }
        assertRefused("chk_loan_insider_end_proposed") { at.insider { endsOn = at.tenant.today } }
        assertRefused("chk_loan_insider_ended") {
            at.insider {
                endedBy = at.tenant.checker
                endedAt = OffsetDateTime.now()
            }
        }
        assertRefused("chk_loan_insider_end_self_approved") {
            at.insider { ending(at.tenant.maker, at.tenant.maker) }
        }
        at.insider { ending(at.tenant.maker, at.tenant.checker) }
        at.insider()
        assertRefused("uq_loan_insider_login") { at.insider() }
        at.insider { capacity = "MANAGER" }
    }

    @Test
    fun `one figure waits, and one is approved for a day`() {
        val at = Setting()
        assertRefused("chk_core_capital_figure_amount") { at.figure { amount = BigDecimal.ZERO } }
        assertRefused("chk_core_capital_figure_source_note") { at.figure { sourceNote = " " } }
        at.figure()
        assertRefused("uq_core_capital_figure_pending") { at.figure() }
        at.figure { approve(at) }
        assertRefused("uq_core_capital_figure_approved") { at.figure { approve(at) } }
    }

    @Test
    fun `the application role never rewrites or deletes what was proposed`() {
        assertPrivilegeRefused("APPROVAL_POLICY") {
            dsl.update(APPROVAL_POLICY).set(APPROVAL_POLICY.NAME, "x").execute()
        }
        assertPrivilegeRefused("APPROVAL_POLICY_STAGE") {
            dsl.update(APPROVAL_POLICY_STAGE).set(APPROVAL_POLICY_STAGE.QUORUM, 1).execute()
        }
        assertPrivilegeRefused("LOAN_INSIDER") {
            dsl.update(LOAN_INSIDER).set(LOAN_INSIDER.CAPACITY, "BOARD").execute()
        }
        assertPrivilegeRefused("CORE_CAPITAL_FIGURE") {
            dsl
                .update(
                    CORE_CAPITAL_FIGURE,
                ).set(CORE_CAPITAL_FIGURE.AMOUNT, BigDecimal.ONE)
                .execute()
        }
        listOf(APPROVAL_POLICY, APPROVAL_POLICY_STAGE, LOAN_INSIDER, CORE_CAPITAL_FIGURE).forEach {
            assertPrivilegeRefused(it.name) { dsl.deleteFrom(it).execute() }
        }
    }

    private fun LoanInsiderRecord.ending(
        asked: UUID,
        agreed: UUID,
    ) {
        endProposedBy = asked
        endProposedAt = OffsetDateTime.now()
        endsOn = effectiveFrom
        endedBy = agreed
        endedAt = OffsetDateTime.now()
    }

    private fun CoreCapitalFigureRecord.approve(at: Setting) {
        status = "APPROVED"
        decidedBy = at.tenant.checker
        decidedAt = OffsetDateTime.now()
    }

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException> { write() }
        val cause = generateSequence<Throwable>(refusal) { it.cause }.last { it is PSQLException }
        assertEquals(constraint, (cause as PSQLException).serverErrorMessage?.constraint)
    }
}
