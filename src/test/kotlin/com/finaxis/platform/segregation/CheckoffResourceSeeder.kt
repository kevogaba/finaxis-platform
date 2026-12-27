package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_SCHEDULE_LINE
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Plants what a tenant's employer is asked to deduct (#575): one built month and the next one. */
internal class CheckoffResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The cycles of [organisation], over what is [seeded]; [file] is one no route reads. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
        file: UUID,
    ): Map<ResourceKind, UUID> {
        val month =
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
                .fetchSingle()
                .value1()!!
                .withDayOfMonth(1)
        val employer = seeded.getValue(ResourceKind.EMPLOYER)
        val built = cycle(organisation, employer, month)
        dsl
            .update(CHECKOFF_CYCLE)
            .set(CHECKOFF_CYCLE.STATUS, "SCHEDULED")
            .set(CHECKOFF_CYCLE.SCHEDULE_RUN, 1)
            .set(
                CHECKOFF_CYCLE.SCHEDULE_PROFILE_ID,
                seeded.getValue(ResourceKind.CHECKOFF_FILE_PROFILE),
            ).set(CHECKOFF_CYCLE.SCHEDULE_AS_OF, month)
            .set(CHECKOFF_CYCLE.SCHEDULE_REQUESTED_BY, admin)
            .set(CHECKOFF_CYCLE.SCHEDULE_OBJECT_ID, file)
            .set(CHECKOFF_CYCLE.SCHEDULE_DIGEST, ByteArray(DIGEST_BYTES))
            .set(CHECKOFF_CYCLE.LINE_COUNT, 1)
            .set(CHECKOFF_CYCLE.EXCLUDED_COUNT, 0)
            .set(CHECKOFF_CYCLE.EXPECTED_AMOUNT, BigDecimal.TEN)
            .set(CHECKOFF_CYCLE.SCHEDULED_AT, OffsetDateTime.now())
            .where(CHECKOFF_CYCLE.ID.eq(built))
            .execute()
        dsl
            .insertInto(CHECKOFF_SCHEDULE_LINE)
            .set(CHECKOFF_SCHEDULE_LINE.ORGANISATION_ID, organisation)
            .set(CHECKOFF_SCHEDULE_LINE.CHECKOFF_CYCLE_ID, built)
            .set(CHECKOFF_SCHEDULE_LINE.SCHEDULE_RUN, 1)
            .set(
                CHECKOFF_SCHEDULE_LINE.MEMBER_ID,
                seeded.getValue(ResourceKind.CHANGED_MEMBER),
            ).set(CHECKOFF_SCHEDULE_LINE.OBLIGATION_TYPE, "LOAN")
            .set(CHECKOFF_SCHEDULE_LINE.OBLIGATION_REFERENCE, marker)
            .set(CHECKOFF_SCHEDULE_LINE.EXPECTED_AMOUNT, BigDecimal.TEN)
            .set(CHECKOFF_SCHEDULE_LINE.OVERDUE_AMOUNT, BigDecimal.ZERO)
            .set(CHECKOFF_SCHEDULE_LINE.CREATED_AT, OffsetDateTime.now())
            .execute()
        val remittance = remittance(organisation, admin, built, seeded, file)
        return mapOf(
            ResourceKind.CHECKOFF_CYCLE to built,
            ResourceKind.CHECKOFF_REMITTANCE to remittance,
            ResourceKind.CHECKOFF_REMITTANCE_LINE to
                line(organisation, remittance, seeded.getValue(ResourceKind.CHANGED_MEMBER)),
            ResourceKind.OPEN_CHECKOFF_CYCLE to
                cycle(organisation, employer, month.plusMonths(1)),
        )
    }

    private fun remittance(
        organisation: UUID,
        admin: UUID,
        cycle: UUID,
        seeded: Map<ResourceKind, UUID>,
        file: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CHECKOFF_REMITTANCE)
            .set(CHECKOFF_REMITTANCE.ORGANISATION_ID, organisation)
            .set(CHECKOFF_REMITTANCE.CHECKOFF_CYCLE_ID, cycle)
            .set(
                CHECKOFF_REMITTANCE.FILE_PROFILE_ID,
                seeded.getValue(ResourceKind.CHECKOFF_FILE_PROFILE),
            ).set(CHECKOFF_REMITTANCE.STORED_OBJECT_ID, file)
            .set(CHECKOFF_REMITTANCE.CONTENT_DIGEST, ByteArray(DIGEST_BYTES))
            .set(CHECKOFF_REMITTANCE.STATUS, "READ")
            .set(CHECKOFF_REMITTANCE.LINE_COUNT, 1)
            .set(CHECKOFF_REMITTANCE.FILE_AMOUNT, BigDecimal.TEN)
            .set(CHECKOFF_REMITTANCE.CREATED_AT, now)
            .set(CHECKOFF_REMITTANCE.CREATED_BY, admin)
            .set(CHECKOFF_REMITTANCE.UPDATED_AT, now)
            .returning(CHECKOFF_REMITTANCE.ID)
            .fetchSingle()
            .id!!
    }

    private fun line(
        organisation: UUID,
        remittance: UUID,
        member: UUID,
    ): UUID =
        dsl
            .insertInto(CHECKOFF_REMITTANCE_LINE)
            .set(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID, organisation)
            .set(CHECKOFF_REMITTANCE_LINE.CHECKOFF_REMITTANCE_ID, remittance)
            .set(CHECKOFF_REMITTANCE_LINE.LINE_NUMBER, 1)
            .set(CHECKOFF_REMITTANCE_LINE.MEMBER_ID, member)
            .set(CHECKOFF_REMITTANCE_LINE.AMOUNT, BigDecimal.TEN)
            .set(CHECKOFF_REMITTANCE_LINE.EXPECTED_AMOUNT, BigDecimal.TEN)
            .set(CHECKOFF_REMITTANCE_LINE.VARIANCE_KIND, "NONE")
            .set(CHECKOFF_REMITTANCE_LINE.CREATED_AT, OffsetDateTime.now())
            .returning(CHECKOFF_REMITTANCE_LINE.ID)
            .fetchSingle()
            .id!!

    private fun cycle(
        organisation: UUID,
        employer: UUID,
        period: LocalDate,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CHECKOFF_CYCLE)
            .set(CHECKOFF_CYCLE.ORGANISATION_ID, organisation)
            .set(CHECKOFF_CYCLE.EMPLOYER_ID, employer)
            .set(CHECKOFF_CYCLE.PERIOD, period)
            .set(CHECKOFF_CYCLE.CURRENCY_CODE, "KES")
            .set(CHECKOFF_CYCLE.STATUS, "OPEN")
            .set(CHECKOFF_CYCLE.CREATED_AT, now)
            .set(CHECKOFF_CYCLE.UPDATED_AT, now)
            .returning(CHECKOFF_CYCLE.ID)
            .fetchSingle()
            .id!!
    }

    private companion object {
        const val DIGEST_BYTES = 32
    }
}
