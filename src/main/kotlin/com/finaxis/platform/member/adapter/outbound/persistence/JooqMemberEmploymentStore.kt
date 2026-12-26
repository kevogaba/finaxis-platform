package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.member.application.MemberEmployment
import com.finaxis.platform.member.application.MemberEmploymentStore
import com.finaxis.platform.member.application.NewMemberEmployment
import com.finaxis.platform.member.application.StoredEmployment
import com.finaxis.platform.member.application.checkoff.CheckOffMembers
import com.finaxis.platform.member.application.checkoff.MAX_CHECK_OFF_PAGE
import com.finaxis.platform.member.domain.IdentifierNormalisation
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * `member_employment` in PostgreSQL, and the check-off read port over it. A payroll number is
 * written and read only as a tenant-data envelope bound to its row; the port opens none. Every
 * statement is restricted to one tenant.
 */
@Component
class JooqMemberEmploymentStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : MemberEmploymentStore,
    CheckOffMembers {
    override fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberEmployment> =
        dsl
            .select(MEMBER_EMPLOYMENT.asterisk(), EMPLOYER.CODE, EMPLOYER.NAME)
            .from(MEMBER_EMPLOYMENT)
            .join(EMPLOYER)
            .on(
                EMPLOYER.ORGANISATION_ID.eq(MEMBER_EMPLOYMENT.ORGANISATION_ID),
                EMPLOYER.ID.eq(MEMBER_EMPLOYMENT.EMPLOYER_ID),
            ).where(currentOf(organisationId, memberId))
            .orderBy(MEMBER_EMPLOYMENT.FROM_DATE, MEMBER_EMPLOYMENT.ID)
            .fetch { record ->
                val row = record.into(MEMBER_EMPLOYMENT)
                val id = checkNotNull(row.id)
                MemberEmployment(
                    id = id,
                    employerId = checkNotNull(row.employerId),
                    employerCode = checkNotNull(record[EMPLOYER.CODE]),
                    employerName = checkNotNull(record[EMPLOYER.NAME]),
                    payrollNumber =
                        row.payrollNumberEnc?.let {
                            cipher.decryptText(
                                organisationId,
                                MemberEmploymentCiphertextSource.payrollContext(id),
                                it,
                            )
                        },
                    fromDate = checkNotNull(row.fromDate),
                    toDate = row.toDate,
                )
            }

    override fun currentIndexes(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredEmployment> =
        dsl
            .selectFrom(MEMBER_EMPLOYMENT)
            .where(currentOf(organisationId, memberId))
            .fetch { row ->
                StoredEmployment(
                    id = checkNotNull(row.id),
                    employerId = checkNotNull(row.employerId),
                    payrollIndex = row.payrollBlindIndex,
                    fromDate = checkNotNull(row.fromDate),
                    toDate = row.toDate,
                )
            }

    override fun end(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    ) {
        if (ids.isEmpty()) return
        val now = OffsetDateTime.now()
        dsl
            .update(MEMBER_EMPLOYMENT)
            .set(MEMBER_EMPLOYMENT.ENDED_AT, now)
            .set(MEMBER_EMPLOYMENT.UPDATED_AT, now)
            .set(MEMBER_EMPLOYMENT.UPDATED_BY, actorId)
            .set(MEMBER_EMPLOYMENT.ROW_VERSION, MEMBER_EMPLOYMENT.ROW_VERSION.plus(1))
            .where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_EMPLOYMENT.ID.`in`(ids))
            .execute()
    }

    override fun insert(
        organisationId: UUID,
        memberId: UUID,
        employment: NewMemberEmployment,
        actorId: UUID,
        ended: Boolean,
    ): UUID {
        // The id is needed before the insert: the envelope's context binds it.
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_EMPLOYMENT)
            .set(MEMBER_EMPLOYMENT.ID, id)
            .set(MEMBER_EMPLOYMENT.ORGANISATION_ID, organisationId)
            .set(MEMBER_EMPLOYMENT.MEMBER_ID, memberId)
            .set(MEMBER_EMPLOYMENT.EMPLOYER_ID, employment.employerId)
            .set(
                MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC,
                employment.payrollNumber?.let {
                    cipher.encryptText(
                        organisationId,
                        MemberEmploymentCiphertextSource.payrollContext(id),
                        it,
                    )
                },
            ).set(MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX, employment.payrollIndex)
            .set(MEMBER_EMPLOYMENT.FROM_DATE, employment.fromDate)
            .set(MEMBER_EMPLOYMENT.TO_DATE, employment.toDate)
            .set(MEMBER_EMPLOYMENT.ENDED_AT, now.takeIf { ended })
            .set(MEMBER_EMPLOYMENT.CREATED_AT, now)
            .set(MEMBER_EMPLOYMENT.CREATED_BY, actorId)
            .set(MEMBER_EMPLOYMENT.UPDATED_AT, now)
            .set(MEMBER_EMPLOYMENT.UPDATED_BY, actorId)
            .execute()
        return id
    }

    override fun byEmployer(
        organisationId: UUID,
        employerId: UUID,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID> =
        covered(organisationId, MEMBER_EMPLOYMENT.EMPLOYER_ID.eq(employerId), on, after, limit)

    override fun byCheckOffCode(
        organisationId: UUID,
        checkOffCode: String,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID> {
        // Compared in the form the register stores.
        val code = IdentifierNormalisation.shortReference(checkOffCode) ?: return emptyList()
        return covered(
            organisationId,
            MEMBER_EMPLOYMENT.EMPLOYER_ID.`in`(
                dsl
                    .select(EMPLOYER.ID)
                    .from(EMPLOYER)
                    .where(EMPLOYER.ORGANISATION_ID.eq(organisationId))
                    .and(EMPLOYER.CHECK_OFF_CODE.eq(code)),
            ),
            on,
            after,
            limit,
        )
    }

    private fun covered(
        organisationId: UUID,
        employers: Condition,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID> {
        require(limit in 1..MAX_CHECK_OFF_PAGE) { "limit must be 1 to $MAX_CHECK_OFF_PAGE" }
        var condition =
            MEMBER_EMPLOYMENT.ORGANISATION_ID
                .eq(organisationId)
                .and(employers)
                .and(MEMBER_EMPLOYMENT.ENDED_AT.isNull)
                .and(MEMBER_EMPLOYMENT.FROM_DATE.le(on))
                .and(MEMBER_EMPLOYMENT.TO_DATE.isNull.or(MEMBER_EMPLOYMENT.TO_DATE.ge(on)))
                .and(MEMBER.STATUS.`in`(ADMITTED))
        after?.let { condition = condition.and(MEMBER_EMPLOYMENT.MEMBER_ID.gt(it)) }
        return dsl
            .selectDistinct(MEMBER_EMPLOYMENT.MEMBER_ID)
            .from(MEMBER_EMPLOYMENT)
            .join(MEMBER)
            .on(
                MEMBER.ORGANISATION_ID.eq(MEMBER_EMPLOYMENT.ORGANISATION_ID),
                MEMBER.ID.eq(MEMBER_EMPLOYMENT.MEMBER_ID),
            ).where(condition)
            .orderBy(MEMBER_EMPLOYMENT.MEMBER_ID)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }
    }

    private fun currentOf(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_EMPLOYMENT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_EMPLOYMENT.MEMBER_ID.eq(memberId))
            .and(MEMBER_EMPLOYMENT.ENDED_AT.isNull)

    private companion object {
        val ADMITTED =
            listOf(
                MemberStatus.ACTIVE,
                MemberStatus.DORMANT,
                MemberStatus.SUSPENDED,
                MemberStatus.EXITING,
            ).map { it.name }
    }
}
