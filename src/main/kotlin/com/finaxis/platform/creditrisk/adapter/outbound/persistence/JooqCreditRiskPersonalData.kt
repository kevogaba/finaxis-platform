package com.finaxis.platform.creditrisk.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.GuaranteeRecord
import com.finaxis.platform.jooq.tables.references.GUARANTEE
import com.finaxis.platform.jooq.tables.references.GUARANTEE_MOVEMENT
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.ZoneOffset
import java.util.UUID

/**
 * The guarantees a member gave and the ones given for them, for the access export. It names no
 * other member. Nobody types a word on a guarantee, so an erasure has nothing to forget here.
 */
@Component
class JooqCreditRiskPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> {
        val entries = movements(organisationId, memberId)
        return dsl
            .selectFrom(GUARANTEE)
            .where(GUARANTEE.ORGANISATION_ID.eq(organisationId))
            .and(
                GUARANTEE.GUARANTOR_MEMBER_ID
                    .eq(memberId)
                    .or(GUARANTEE.BORROWER_MEMBER_ID.eq(memberId)),
            ).orderBy(GUARANTEE.ID)
            .fetch { row ->
                val given = row.guarantorMemberId == memberId
                row.toHolding(
                    if (given) "GUARANTEE_GIVEN" else "GUARANTEE_RECEIVED",
                    if (given) entries[row.id].orEmpty() else emptyList(),
                )
            }
    }

    private fun GuaranteeRecord.toHolding(
        kind: String,
        entries: List<MemberHoldingEntry>,
    ) = MemberHolding(
        kind = kind,
        accountNumber = null,
        openedOn =
            checkNotNull(createdAt).withOffsetSameInstant(ZoneOffset.UTC).toLocalDate(),
        closedOn = endedOn,
        currencyCode = checkNotNull(currencyCode),
        balance = checkNotNull(exposure),
        entries = entries,
        notes =
            listOf(checkNotNull(status), "Guaranteed: ${checkNotNull(amount).toPlainString()}"),
    )

    private fun movements(
        organisationId: UUID,
        memberId: UUID,
    ): Map<UUID?, List<MemberHoldingEntry>> =
        dsl
            .select(GUARANTEE_MOVEMENT.asterisk())
            .from(GUARANTEE_MOVEMENT)
            .join(GUARANTEE)
            .on(GUARANTEE.ORGANISATION_ID.eq(GUARANTEE_MOVEMENT.ORGANISATION_ID))
            .and(GUARANTEE.ID.eq(GUARANTEE_MOVEMENT.GUARANTEE_ID))
            .where(GUARANTEE_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(GUARANTEE.GUARANTOR_MEMBER_ID.eq(memberId))
            .orderBy(GUARANTEE_MOVEMENT.ID)
            .fetchInto(GUARANTEE_MOVEMENT)
            .groupBy({ it.guaranteeId }, {
                MemberHoldingEntry(
                    date = checkNotNull(it.valueDate),
                    type = checkNotNull(it.movementType),
                    amount = checkNotNull(it.amount),
                    reason = null,
                )
            })
}
