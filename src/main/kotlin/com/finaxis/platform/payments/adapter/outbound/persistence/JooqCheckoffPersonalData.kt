package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_SCHEDULE_LINE
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * What an employer was asked to deduct from a member and what it said it did, for the access export
 * (#575, #581). Amounts and months are financial records, so an erasure leaves them; it removes the
 * payroll number of a line whose money turned out to be the member's.
 */
@Component
class JooqCheckoffPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> = asked(organisationId, memberId) + deducted(organisationId, memberId)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(CHECKOFF_REMITTANCE_LINE)
            .set(CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC, null as String?)
            .where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC.isNotNull)
            .and(
                CHECKOFF_REMITTANCE_LINE.RECEIPT_ID.`in`(
                    DSL
                        .select(RECEIPT.ID)
                        .from(RECEIPT)
                        .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                        .and(ReceiptNaming.lastNamed().eq(memberId)),
                ),
            ).execute()
    }

    private fun deducted(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .select(CHECKOFF_CYCLE, CHECKOFF_REMITTANCE_LINE)
            .from(CHECKOFF_REMITTANCE_LINE)
            .join(CHECKOFF_REMITTANCE)
            .on(CHECKOFF_REMITTANCE.ORGANISATION_ID.eq(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID))
            .and(CHECKOFF_REMITTANCE.ID.eq(CHECKOFF_REMITTANCE_LINE.CHECKOFF_REMITTANCE_ID))
            .join(CHECKOFF_CYCLE)
            .on(CHECKOFF_CYCLE.ORGANISATION_ID.eq(CHECKOFF_REMITTANCE.ORGANISATION_ID))
            .and(CHECKOFF_CYCLE.ID.eq(CHECKOFF_REMITTANCE.CHECKOFF_CYCLE_ID))
            .where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(CHECKOFF_REMITTANCE_LINE.MEMBER_ID.eq(memberId))
            .orderBy(CHECKOFF_CYCLE.PERIOD, CHECKOFF_REMITTANCE_LINE.ID)
            .fetch { row ->
                val cycle = checkNotNull(row.value1()).toCycle()
                val line = checkNotNull(row.value2())
                val amount =
                    PaymentAmounts.atMinorUnit(checkNotNull(line.amount), cycle.currencyCode)
                MemberHolding(
                    kind = "CHECKOFF_DEDUCTION",
                    accountNumber = null,
                    openedOn = cycle.period,
                    closedOn = null,
                    currencyCode = cycle.currencyCode,
                    balance = amount,
                    entries =
                        listOf(
                            MemberHoldingEntry(
                                date = cycle.period,
                                type = checkNotNull(line.varianceKind),
                                amount = amount,
                                reason = null,
                            ),
                        ),
                    notes = emptyList(),
                )
            }

    private fun asked(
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
