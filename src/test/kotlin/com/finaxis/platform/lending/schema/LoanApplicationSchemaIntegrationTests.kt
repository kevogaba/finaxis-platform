package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanApplicationRecord
import com.finaxis.platform.jooq.tables.records.LoanApplicationStageRecord
import com.finaxis.platform.jooq.tables.records.LoanDecisionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_STAGE
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.LOAN_DECISION
import com.finaxis.platform.jooq.tables.references.LOAN_DOCUMENT
import com.finaxis.platform.lending.LoanApplicationFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import org.jooq.DSLContext
import org.jooq.JSONB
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
 * What `V140` adds (#608; ERD "Applications"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanApplicationSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanApplicationFixture(context, dsl, database)
    private var number = 0L

    @Test
    fun `an application holds what its state needs`() {
        val at = fixture.office()
        val refusals =
            mapOf<String, LoanApplicationRecord.() -> Unit>(
                "number" to { applicationNumber = 0 },
                "origin" to { origin = "MEMBER" },
                "kind" to {
                    kind = "RENEWAL"
                    changesLoanId = uuidV7()
                },
                "captured" to { capturedBy = null },
                "amounts" to { requestedAmount = BigDecimal.ZERO },
                "instalments" to { instalments = 0 },
                "purpose" to { purpose = " " },
                "sector" to { economicSector = "dairy" },
                "flags" to { flags = arrayOf("RICH") },
                "appraisal" to { appraisal = JSONB.valueOf("{}") },
                "round" to { round = -1 },
                "status" to { status = "LOST" },
                "submitted" to { status = "IN_REVIEW" },
                "reason" to { statusReason = "" },
                "offer" to { offer = JSONB.valueOf("{}") },
                "acceptance" to { acceptanceMethod = "SIGNED_AGREEMENT" },
            )
        refusals.forEach { (name, change) ->
            assertRefused("chk_loan_application_$name") { application(at, change) }
        }
        assertRefused("chk_loan_application_submitted") {
            reviewed(at) { creditConsent = false }
        }
        assertRefused("chk_loan_application_decided") {
            reviewed(at) {
                status = "REJECTED"
                refusalCode = "OTHER"
            }
        }
        assertRefused("chk_loan_application_refusal") {
            reviewed(at) {
                status = "REJECTED"
                decidedOn = at.tenant.today
            }
        }
    }

    @Test
    fun `an application has its own number and names only what its tenant has`() {
        val at = fixture.office()
        val first = application(at)
        assertRefused("uq_loan_application_number") {
            application(at) { applicationNumber = first.applicationNumber }
        }
        val other = fixture.office()
        assertRefused("fk_loan_application_member") {
            application(at) { memberId = fixture.lending.member(other.tenant) }
        }
        assertRefused("fk_loan_application_version") {
            application(at) { loanProductVersionId = other.version }
        }
        assertRefused("fk_loan_application_branch") {
            application(at) { branchId = other.tenant.branch }
        }
        assertRefused("fk_loan_application_policy") {
            reviewed(at) { approvalPolicyId = other.society.policy }
        }
    }

    @Test
    fun `one stage is open at a time, and each person decides once at it`() {
        val at = fixture.office()
        val application = reviewed(at)
        val refusals =
            mapOf<String, LoanApplicationStageRecord.() -> Unit>(
                "order" to { quorum = 0 },
                "type" to {
                    stageType = "FRIEND"
                    approvalPolicyStageId = UUID.randomUUID()
                },
                "source" to { stageType = "BOARD" },
                "status" to { status = "LATE" },
                "times" to { closedAt = OffsetDateTime.now() },
            )
        refusals.forEach { (name, change) ->
            assertRefused("chk_loan_application_stage_$name") { stage(application, change) }
        }
        val open = stage(application)
        assertRefused("uq_loan_application_stage_sequence") { stage(application) }
        assertRefused("uq_loan_application_stage_open") { stage(application) { sequence = 2 } }

        val decisions =
            mapOf<String, LoanDecisionRecord.() -> Unit>(
                "outcome" to { outcome = "MAYBE" },
                "amount" to { amount = BigDecimal.ZERO },
                "no_interest" to { noInterestDeclared = false },
                "overridden" to { overriddenRules = arrayOf("SINGLE_BORROWER") },
                "reason" to { outcome = "REJECT" },
            )
        decisions.forEach { (name, change) ->
            assertRefused("chk_loan_decision_$name") { decision(open, at, change) }
        }
        decision(open, at)
        assertRefused("uq_loan_decision") { decision(open, at) }
    }

    @Test
    fun `the application role rewrites progress only, and deletes nothing`() {
        val at = fixture.office()
        val application = application(at)
        val mine = LOAN_APPLICATION.ID.eq(application.id)
        val fixed =
            listOf(
                { dsl.update(LOAN_APPLICATION).set(LOAN_APPLICATION.APPLICATION_NUMBER, 9) },
                { dsl.update(LOAN_APPLICATION).set(LOAN_APPLICATION.CAPTURED_BY, at.captor) },
                { dsl.update(LOAN_APPLICATION).set(LOAN_APPLICATION.BRANCH_ID, at.tenant.branch) },
            )
        fixed.forEach { change ->
            assertPrivilegeRefused("a fixed column") { change().where(mine).execute() }
        }
        listOf(
            LOAN_APPLICATION,
            LOAN_APPLICATION_STAGE,
            LOAN_DECISION,
            LOAN_DOCUMENT,
            LOAN_APPLICATION_TRANSITION_LOG,
        ).forEach { table ->
            assertPrivilegeRefused(table.name) { dsl.deleteFrom(table).execute() }
        }
        assertPrivilegeRefused("a decision") {
            dsl.update(LOAN_DECISION).set(LOAN_DECISION.OUTCOME, "APPROVE").execute()
        }
    }

    private fun application(
        at: Office,
        change: LoanApplicationRecord.() -> Unit = {},
    ): LoanApplicationRecord =
        dsl.newRecord(LOAN_APPLICATION).apply {
            organisationId = at.tenant.id
            applicationNumber = ++number
            origin = "STAFF"
            kind = "NEW"
            memberId = fixture.lending.member(at.tenant)
            branchId = at.tenant.branch
            capturedBy = at.captor
            loanProductVersionId = at.version
            requestedAmount = BigDecimal("5000")
            instalments = 12
            status = "DRAFT"
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun reviewed(
        at: Office,
        change: LoanApplicationRecord.() -> Unit = {},
    ) = application(at) {
        status = "IN_REVIEW"
        round = 1
        insiderDeclared = false
        creditConsent = true
        approvalPolicyId = at.society.policy
        submittedBy = at.captor
        submittedOn = at.tenant.today
        decideBy = at.tenant.today
        change()
    }

    private fun stage(
        application: LoanApplicationRecord,
        change: LoanApplicationStageRecord.() -> Unit = {},
    ): LoanApplicationStageRecord =
        dsl.newRecord(LOAN_APPLICATION_STAGE).apply {
            organisationId = application.organisationId
            loanApplicationId = application.id
            round = 1
            sequence = 1
            stageType = "APPRAISAL"
            quorum = 1
            status = "OPEN"
            openedAt = OffsetDateTime.now()
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun decision(
        stage: LoanApplicationStageRecord,
        at: Office,
        change: LoanDecisionRecord.() -> Unit = {},
    ): LoanDecisionRecord =
        dsl.newRecord(LOAN_DECISION).apply {
            organisationId = stage.organisationId
            loanApplicationStageId = stage.id
            loanApplicationId = stage.loanApplicationId
            decidedBy = at.tenant.checker
            permissionUsed = "loan.approve"
            outcome = "APPROVE"
            amount = BigDecimal("5000")
            noInterestDeclared = true
            createdAt = OffsetDateTime.now()
            change()
            insert()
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
