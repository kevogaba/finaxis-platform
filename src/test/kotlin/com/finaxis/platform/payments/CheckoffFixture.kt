package com.finaxis.platform.payments

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.member.adapter.outbound.persistence.MemberEmploymentCiphertextSource
import com.finaxis.platform.payments.PaymentFixture.Tenant
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Employers and their staff for the tests of check-off (#575), written as `member` stores them. */
internal class CheckoffFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
) {
    /** The employment of one member. */
    data class Job(
        val employer: UUID,
        val payrollNumber: String?,
        val from: LocalDate = LocalDate.of(2020, 1, 1),
        val until: LocalDate? = null,
    )

    /** An approved employer of [tenant], in use unless [status] says otherwise. */
    fun employer(
        tenant: Tenant,
        code: String,
        checkOffCode: String? = null,
        status: String = "ACTIVE",
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(EMPLOYER)
            .set(EMPLOYER.ORGANISATION_ID, tenant.id)
            .set(EMPLOYER.CODE, code)
            .set(EMPLOYER.NAME, "Employer $code")
            .set(EMPLOYER.CHECK_OFF_CODE, checkOffCode)
            .set(EMPLOYER.STATUS, status)
            .set(EMPLOYER.PROPOSED_BY, tenant.maker)
            .set(EMPLOYER.DECIDED_BY, tenant.checker)
            .set(EMPLOYER.DECIDED_AT, now)
            .set(EMPLOYER.CREATED_AT, now)
            .set(EMPLOYER.UPDATED_AT, now)
            .returning(EMPLOYER.ID)
            .fetchSingle()
            .id!!
    }

    /** Has [member] of [tenant] work in [job]. */
    fun employ(
        tenant: Tenant,
        member: UUID,
        job: Job,
    ) {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_EMPLOYMENT)
            .set(MEMBER_EMPLOYMENT.ID, id)
            .set(MEMBER_EMPLOYMENT.ORGANISATION_ID, tenant.id)
            .set(MEMBER_EMPLOYMENT.MEMBER_ID, member)
            .set(MEMBER_EMPLOYMENT.EMPLOYER_ID, job.employer)
            .set(
                MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC,
                job.payrollNumber?.let { sealed(tenant, id, it) },
            ).set(
                MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX,
                job.payrollNumber?.let(::index),
            ).set(MEMBER_EMPLOYMENT.FROM_DATE, job.from)
            .set(MEMBER_EMPLOYMENT.TO_DATE, job.until)
            .set(MEMBER_EMPLOYMENT.CREATED_AT, now)
            .set(MEMBER_EMPLOYMENT.UPDATED_AT, now)
            .execute()
    }

    /** Calls [member] by [name]. */
    fun rename(
        member: UUID,
        name: String,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.DISPLAY_NAME, name)
            .where(MEMBER.ID.eq(member))
            .execute()
    }

    /**
     * Has [member] leave the society on [day], as a completed exit leaves it: the move is logged
     * first and then the employments end.
     */
    fun leave(
        member: UUID,
        day: LocalDate,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, "EXITED")
            .set(MEMBER.ADMITTED_ON, day)
            .set(MEMBER.EXITED_ON, day)
            .where(MEMBER.ID.eq(member))
            .execute()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_TRANSITION_LOG)
            .set(
                MEMBER_TRANSITION_LOG.ORGANISATION_ID,
                dsl.fetchValue(MEMBER.ORGANISATION_ID, MEMBER.ID.eq(member)),
            ).set(MEMBER_TRANSITION_LOG.ENTITY_ID, member)
            .set(MEMBER_TRANSITION_LOG.TRANSITION_NAME, "COMPLETE_EXIT")
            .set(MEMBER_TRANSITION_LOG.STATUS_FROM, "EXITING")
            .set(MEMBER_TRANSITION_LOG.STATUS_TO, "EXITED")
            .set(MEMBER_TRANSITION_LOG.CREATED_AT, now)
            .set(MEMBER_TRANSITION_LOG.UPDATED_AT, now)
            .execute()
        endWork(member)
    }

    /** Removes the employments of [member], as a change that replaces them does. */
    fun endWork(member: UUID) {
        dsl
            .update(MEMBER_EMPLOYMENT)
            .set(MEMBER_EMPLOYMENT.ENDED_AT, OffsetDateTime.now())
            .where(MEMBER_EMPLOYMENT.MEMBER_ID.eq(member))
            .and(MEMBER_EMPLOYMENT.ENDED_AT.isNull)
            .execute()
    }

    private fun sealed(
        tenant: Tenant,
        employment: UUID,
        payrollNumber: String,
    ): String =
        checkNotNull(
            context.getBean(TransactionTemplate::class.java).execute {
                TenantDataScope.within(tenant.id) {
                    context.getBean(TenantDataCipher::class.java).encryptText(
                        tenant.id,
                        MemberEmploymentCiphertextSource.payrollContext(employment),
                        payrollNumber,
                    )
                }
            },
        )

    /** Not the tenant's own index, which no test of a schedule reads. */
    private fun index(payrollNumber: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(payrollNumber.toByteArray())
}
