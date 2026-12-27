package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.application.checkoff.CheckOffEmployee
import com.finaxis.platform.member.application.checkoff.CheckOffEmployer
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.member.application.checkoff.CheckOffPayrollQuery
import com.finaxis.platform.member.application.checkoff.CheckOffStanding
import com.finaxis.platform.member.application.checkoff.MAX_CHECK_OFF_PAGE
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** The staff of an employer over `member_employment`; tenant-scoped throughout. */
@Component
class JooqCheckOffPayroll(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : CheckOffPayroll {
    override fun employer(
        organisationId: UUID,
        employerId: UUID,
    ): CheckOffEmployer? =
        dsl
            .select(EMPLOYER.ID, EMPLOYER.CODE, EMPLOYER.CHECK_OFF_CODE, EMPLOYER.STATUS)
            .from(EMPLOYER)
            .where(EMPLOYER.ORGANISATION_ID.eq(organisationId))
            .and(EMPLOYER.ID.eq(employerId))
            .and(EMPLOYER.STATUS.`in`(EmployerStatus.ACTIVE.name, EmployerStatus.INACTIVE.name))
            .fetchOne {
                CheckOffEmployer(
                    id = checkNotNull(it[EMPLOYER.ID]),
                    code = checkNotNull(it[EMPLOYER.CODE]),
                    checkOffCode = it[EMPLOYER.CHECK_OFF_CODE],
                    active = it[EMPLOYER.STATUS] == EmployerStatus.ACTIVE.name,
                )
            }

    /** Of several employments at one employer the latest counts. */
    override fun employees(
        query: CheckOffPayrollQuery,
        after: UUID?,
        limit: Int,
    ): List<CheckOffEmployee> {
        require(limit in 1..MAX_CHECK_OFF_PAGE) { "limit must be 1 to $MAX_CHECK_OFF_PAGE" }
        val employment = MEMBER_EMPLOYMENT
        var condition =
            employment.ORGANISATION_ID
                .eq(query.organisationId)
                .and(employment.EMPLOYER_ID.eq(query.employerId))
                .and(employment.FROM_DATE.le(query.on))
                .and(employment.TO_DATE.isNull.or(employment.TO_DATE.ge(query.leftSince)))
                .and(
                    MEMBER.STATUS
                        .`in`(ADMITTED)
                        .and(employment.ENDED_AT.isNull)
                        .or(MEMBER.EXITED_ON.ge(query.leftSince).and(endedByExit())),
                )
        after?.let { condition = condition.and(employment.MEMBER_ID.gt(it)) }
        return dsl
            .select(
                employment.ID,
                employment.MEMBER_ID,
                employment.PAYROLL_NUMBER_ENC,
                employment.TO_DATE,
                MEMBER.DISPLAY_NAME,
                MEMBER.STATUS,
                DSL.field(recordedAsDead()).`as`(DEAD),
            ).distinctOn(employment.MEMBER_ID)
            .from(employment)
            .join(MEMBER)
            .on(
                MEMBER.ORGANISATION_ID.eq(employment.ORGANISATION_ID),
                MEMBER.ID.eq(employment.MEMBER_ID),
            ).where(condition)
            .orderBy(employment.MEMBER_ID, employment.FROM_DATE.desc())
            .limit(limit)
            .fetch { toEmployee(query, it) }
    }

    private fun toEmployee(
        query: CheckOffPayrollQuery,
        row: Record,
    ) = CheckOffEmployee(
        memberId = checkNotNull(row[MEMBER_EMPLOYMENT.MEMBER_ID]),
        name = checkNotNull(row[MEMBER.DISPLAY_NAME]),
        payrollNumber =
            row[MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC]?.let {
                cipher.decryptText(
                    query.organisationId,
                    MemberEmploymentCiphertextSource.payrollContext(
                        checkNotNull(row[MEMBER_EMPLOYMENT.ID]),
                    ),
                    it,
                )
            },
        standing =
            standing(
                row[MEMBER.STATUS] in ADMITTED && row[DEAD] != true,
                row[MEMBER_EMPLOYMENT.TO_DATE],
                query.on,
            ),
    )

    private fun standing(
        isMember: Boolean,
        until: LocalDate?,
        on: LocalDate,
    ): CheckOffStanding =
        when {
            !isMember -> CheckOffStanding.NOT_ACTIVE
            until != null && until.isBefore(on) -> CheckOffStanding.LEFT_EMPLOYER
            else -> CheckOffStanding.EMPLOYED
        }

    /**
     * An exit ends the employments a member still has, after it logged the move. One that ended
     * before was replaced or taken away, and says nothing of where the member worked last.
     */
    private fun endedByExit() =
        MEMBER_EMPLOYMENT.ENDED_AT.ge(
            DSL
                .select(DSL.max(MEMBER_TRANSITION_LOG.CREATED_AT))
                .from(MEMBER_TRANSITION_LOG)
                .where(MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(MEMBER_EMPLOYMENT.ORGANISATION_ID))
                .and(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(MEMBER_EMPLOYMENT.MEMBER_ID))
                .and(MEMBER_TRANSITION_LOG.STATUS_TO.eq(MemberStatus.EXITED.name)),
        )

    private fun recordedAsDead() =
        DSL.exists(
            DSL
                .selectOne()
                .from(MEMBER_EXIT)
                .where(MEMBER_EXIT.ORGANISATION_ID.eq(MEMBER_EMPLOYMENT.ORGANISATION_ID))
                .and(MEMBER_EXIT.MEMBER_ID.eq(MEMBER_EMPLOYMENT.MEMBER_ID))
                .and(MEMBER_EXIT.STATUS.eq(MemberExitStatus.REQUESTED.name))
                .and(MEMBER_EXIT.EXIT_KIND.eq(MemberExitKind.DECEASED.name)),
        )

    private companion object {
        val DEAD = DSL.field(DSL.name("recorded_as_dead"), Boolean::class.javaObjectType)

        val ADMITTED =
            listOf(
                MemberStatus.ACTIVE,
                MemberStatus.DORMANT,
                MemberStatus.SUSPENDED,
                MemberStatus.EXITING,
            ).map { it.name }
    }
}
