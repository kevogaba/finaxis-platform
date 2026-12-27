package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_SCHEDULE_LINE
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * What an employer was asked to deduct from a member, for the access export (#575). Amounts and
 * months are financial records, so an erasure leaves them.
 */
@Component
class JooqCheckoffPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .select(CHECKOFF_CYCLE, CHECKOFF_SCHEDULE_LINE, CHECKOFF_SCHEDULE_LINE.SCHEDULE_RUN)
            .from(CHECKOFF_SCHEDULE_LINE)
            .join(CHECKOFF_CYCLE)
            .on(CHECKOFF_CYCLE.ORGANISATION_ID.eq(CHECKOFF_SCHEDULE_LINE.ORGANISATION_ID))
            .and(CHECKOFF_CYCLE.ID.eq(CHECKOFF_SCHEDULE_LINE.CHECKOFF_CYCLE_ID))
            .where(CHECKOFF_SCHEDULE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(CHECKOFF_SCHEDULE_LINE.MEMBER_ID.eq(memberId))
            .orderBy(
                CHECKOFF_CYCLE.PERIOD,
                CHECKOFF_CYCLE.ID,
                CHECKOFF_SCHEDULE_LINE.SCHEDULE_RUN,
                CHECKOFF_SCHEDULE_LINE.ID,
            ).fetch()
            .groupBy(
                { checkNotNull(it.value1()).toCycle() to checkNotNull(it.value3()) },
                { checkNotNull(it.value2()).toLine() },
            ).map { (schedule, lines) ->
                val (cycle, run) = schedule
                val current = run == cycle.request?.run
                val asked = lines.mapNotNull { it.expectation }
                val open = if (current) asked.sumOf { it.amount } else BigDecimal.ZERO
                MemberHolding(
                    kind = "CHECKOFF",
                    accountNumber = null,
                    openedOn = cycle.period,
                    closedOn = null,
                    currencyCode = cycle.currencyCode,
                    balance = PaymentAmounts.atMinorUnit(open, cycle.currencyCode),
                    entries =
                        asked.map {
                            MemberHoldingEntry(
                                date = cycle.period,
                                type = it.type.name,
                                amount = PaymentAmounts.atMinorUnit(it.amount, cycle.currencyCode),
                                reason = null,
                            )
                        },
                    notes =
                        lines.mapNotNull { it.exclusion?.name } +
                            listOfNotNull(SUPERSEDED.takeUnless { current }),
                )
            }

    private companion object {
        /** Notes a schedule that a later one of the month replaced, which asks for nothing. */
        const val SUPERSEDED = "SUPERSEDED"
    }
}
