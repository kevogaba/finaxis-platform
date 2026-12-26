package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** `V84`'s constraints on `employer` and `member_employment` (#540, ADR 0062 P15). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class EmployerSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = MemberSchemaFixture(dsl)
    private val organisationId = fixture.organisation()
    private val branchId = fixture.branch(organisationId)

    private data class Employer(
        val code: String = "E-${uuidV7()}",
        val status: String = "ACTIVE",
        val proposedName: String? = null,
        val proposedCode: String? = null,
        val proposedStatus: String? = null,
        val proposedBy: UUID = uuidV7(),
        val decidedBy: UUID? = if (status == "PENDING_APPROVAL") null else uuidV7(),
        val reason: String? = null,
        val withdrawn: Boolean = false,
    )

    private fun employer(
        row: Employer = Employer(),
        organisation: UUID = organisationId,
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(EMPLOYER)
            .set(EMPLOYER.ID, id)
            .set(EMPLOYER.ORGANISATION_ID, organisation)
            .set(EMPLOYER.CODE, row.code)
            .set(EMPLOYER.NAME, "Employer")
            .set(EMPLOYER.STATUS, row.status)
            .set(EMPLOYER.PROPOSED_NAME, row.proposedName)
            .set(EMPLOYER.PROPOSED_CHECK_OFF_CODE, row.proposedCode)
            .set(EMPLOYER.PROPOSED_STATUS, row.proposedStatus)
            .set(EMPLOYER.PROPOSED_BY, row.proposedBy)
            .set(EMPLOYER.DECIDED_BY, row.decidedBy)
            .set(EMPLOYER.DECIDED_AT, row.decidedBy?.let { now })
            .set(EMPLOYER.DECISION_REASON, row.reason)
            .set(EMPLOYER.PROPOSAL_WITHDRAWN, row.withdrawn)
            .set(EMPLOYER.CREATED_AT, now)
            .set(EMPLOYER.UPDATED_AT, now)
            .execute()
        return id
    }

    private fun employment(
        link: Pair<UUID, UUID>,
        from: String,
        to: String? = null,
        index: ByteArray? = null,
        endedAt: OffsetDateTime? = null,
    ) {
        val (member, employer) = link
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_EMPLOYMENT)
            .set(MEMBER_EMPLOYMENT.ORGANISATION_ID, organisationId)
            .set(MEMBER_EMPLOYMENT.MEMBER_ID, member)
            .set(MEMBER_EMPLOYMENT.EMPLOYER_ID, employer)
            .set(MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC, index?.let { "not-read" })
            .set(MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX, index)
            .set(MEMBER_EMPLOYMENT.FROM_DATE, LocalDate.parse(from))
            .set(MEMBER_EMPLOYMENT.TO_DATE, to?.let(LocalDate::parse))
            .set(MEMBER_EMPLOYMENT.ENDED_AT, endedAt)
            .set(MEMBER_EMPLOYMENT.CREATED_AT, now)
            .set(MEMBER_EMPLOYMENT.UPDATED_AT, now)
            .execute()
    }

    private fun member() = fixture.member(organisationId, branchId)

    @Test
    fun `an employer is pending exactly while nobody has decided it, never by its proposer`() {
        listOf(
            "chk_employer_pending" to Employer(status = "PENDING_APPROVAL", decidedBy = uuidV7()),
            "chk_employer_pending" to Employer(proposedName = "New"),
            "chk_employer_pending" to Employer(decidedBy = null),
            "chk_employer_status" to Employer(status = "ARCHIVED"),
            "chk_employer_rejected_reason" to Employer(status = "REJECTED"),
            "chk_employer_proposed_status" to
                Employer(proposedStatus = "ACTIVE", decidedBy = null),
            "chk_employer_one_proposal" to
                Employer(proposedName = "New", proposedStatus = "INACTIVE", decidedBy = null),
            "chk_employer_proposed_code" to Employer(proposedCode = "CO", decidedBy = uuidV7()),
        ).forEach { (constraint, row) -> assertViolates(constraint) { employer(row) } }
        employer(Employer(proposedStatus = "INACTIVE", decidedBy = null))
    }

    /** `V102` moved the second person to the tenant's switch, enforced by the service. */
    @Test
    fun `the schema allows a proposer's own approval and rejection`() {
        val maker = uuidV7()
        employer(Employer(proposedBy = maker, decidedBy = maker))
        employer(
            Employer(status = "REJECTED", proposedBy = maker, decidedBy = maker, reason = "No"),
        )
    }

    @Test
    fun `a withdrawal is the proposer's own decision`() {
        val maker = uuidV7()
        listOf(
            "chk_employer_withdrawn_by_proposer" to Employer(withdrawn = true),
            "chk_employer_withdrawn" to Employer(status = "WITHDRAWN"),
            "chk_employer_withdrawn" to
                Employer(
                    status = "PENDING_APPROVAL",
                    withdrawn = true,
                ),
        ).forEach { (constraint, row) -> assertViolates(constraint) { employer(row) } }
        employer(
            Employer(
                status = "WITHDRAWN",
                proposedBy = maker,
                decidedBy = maker,
                withdrawn = true,
            ),
        )
    }

    @Test
    fun `a code is unique per tenant until rejected or withdrawn, a check-off code is shared`() {
        employer(Employer(code = "A"))
        assertViolates("uq_employer_code") { employer(Employer(code = "A")) }
        employer(Employer(code = "B", status = "REJECTED", reason = "No"))
        employer(Employer(code = "B"))
        val maker = uuidV7()
        employer(
            Employer(
                code = "C",
                status = "WITHDRAWN",
                proposedBy = maker,
                decidedBy = maker,
                withdrawn = true,
            ),
        )
        employer(Employer(code = "C"))
        employer(Employer(code = "A"), fixture.organisation())
    }

    @Test
    fun `periods of one employer do not overlap, open ones included`() {
        val member = member()
        val employer = employer()
        employment(member to employer, "2020-01-01", "2021-12-31")

        assertViolates("ex_member_employment_no_overlap") {
            employment(member to employer, "2021-12-31")
        }
        assertViolates("chk_member_employment_period") {
            employment(member to employer, "2030-01-02", "2030-01-01")
        }
        employment(member to employer, "2022-01-01")
        employment(member to employer(), "2020-01-01")
        employment(member to employer, "2020-01-01", endedAt = OffsetDateTime.now())
    }

    @Test
    fun `a payroll number is unique per employer among open employments only`() {
        val employer = employer()
        val index = ByteArray(32) { 7 }
        employment(member() to employer, "2020-01-01", index = index)

        assertViolates("ex_member_employment_payroll") {
            employment(member() to employer, "2021-01-01", index = index)
        }
        assertViolates("chk_member_employment_payroll") {
            employment(member() to employer, "2021-01-01", index = ByteArray(31))
        }
        employment(member() to employer, "2019-01-01", "2019-12-31", index)

        // A fixed-term employment holds its number up to its end date, and frees it after.
        val fixed = ByteArray(32) { 9 }
        employment(member() to employer, "2020-01-01", "2099-12-31", fixed)
        assertViolates("ex_member_employment_payroll") {
            employment(member() to employer, "2099-12-31", "2100-12-31", fixed)
        }
        employment(member() to employer, "2100-01-01", "2100-12-31", fixed)
        employment(member() to employer(), "2020-01-01", index = index)
        employment(
            member() to employer,
            "2020-01-01",
            index = index,
            endedAt = OffsetDateTime.now(),
        )
    }
}
