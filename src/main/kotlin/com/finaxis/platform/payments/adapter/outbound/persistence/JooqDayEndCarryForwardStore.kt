package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.DayEndCarryForwardRecord
import com.finaxis.platform.jooq.tables.references.DAY_END_CARRY_FORWARD
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.dayend.CarriedKind
import com.finaxis.platform.payments.application.dayend.CarriedSubject
import com.finaxis.platform.payments.application.dayend.DayEndCarryForward
import com.finaxis.platform.payments.application.dayend.DayEndCarryForwardStore
import com.finaxis.platform.payments.application.dayend.StatedReason
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Stores `day_end_carry_forward`, which is only ever added to. */
@Component
class JooqDayEndCarryForwardStore(
    private val dsl: DSLContext,
) : DayEndCarryForwardStore {
    override fun stopsTheDay(
        organisationId: UUID,
        subject: CarriedSubject,
        businessDate: LocalDate,
    ): Boolean? = dsl.stops(organisationId, subject, businessDate)

    override fun insert(
        organisationId: UUID,
        subject: CarriedSubject,
        businessDate: LocalDate,
        stated: StatedReason,
    ): DayEndCarryForward? =
        dsl
            .insertInto(DAY_END_CARRY_FORWARD)
            .set(DAY_END_CARRY_FORWARD.ORGANISATION_ID, organisationId)
            .set(DAY_END_CARRY_FORWARD.BUSINESS_DATE, businessDate)
            .set(subject.kind.column(), subject.id)
            .set(DAY_END_CARRY_FORWARD.REASON, stated.reason)
            .set(DAY_END_CARRY_FORWARD.CREATED_AT, OffsetDateTime.now(ZoneOffset.UTC))
            .set(DAY_END_CARRY_FORWARD.CREATED_BY, stated.actorId)
            .onConflictDoNothing()
            .returning()
            .fetchOne()
            ?.toCarryForward()

    override fun list(
        organisationId: UUID,
        businessDate: LocalDate?,
        page: Int,
        size: Int,
    ): PaymentPage<DayEndCarryForward> {
        val ofTenant = DAY_END_CARRY_FORWARD.ORGANISATION_ID.eq(organisationId)
        val condition =
            businessDate?.let { ofTenant.and(DAY_END_CARRY_FORWARD.BUSINESS_DATE.eq(it)) }
                ?: ofTenant
        return PaymentPage(
            items =
                dsl
                    .selectFrom(DAY_END_CARRY_FORWARD)
                    .where(condition)
                    .orderBy(
                        DAY_END_CARRY_FORWARD.BUSINESS_DATE.desc(),
                        DAY_END_CARRY_FORWARD.ID.desc(),
                    ).limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toCarryForward() },
            totalItems = dsl.fetchCount(DAY_END_CARRY_FORWARD, condition).toLong(),
        )
    }

    private fun DayEndCarryForwardRecord.toCarryForward(): DayEndCarryForward {
        val kind = CarriedKind.entries.single { get(it.column()) != null }
        return DayEndCarryForward(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            businessDate = checkNotNull(businessDate),
            subject = CarriedSubject(kind, checkNotNull(get(kind.column()))),
            reason = checkNotNull(reason),
            createdBy = checkNotNull(createdBy),
            createdAt = checkNotNull(createdAt),
        )
    }
}
