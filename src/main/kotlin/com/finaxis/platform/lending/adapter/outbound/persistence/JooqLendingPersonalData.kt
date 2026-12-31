package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.InsiderRelationship
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * What lending holds of a member, for the access export and for erasure (ADR 0069 N18): so far
 * their entries in the insider register.
 */
@Component
class JooqLendingPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings,
    MemberDataEraser {
    /** Each entry as something without an account; the other member of a relation is not named. */
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .select(LOAN_INSIDER, ORGANISATION.BASE_CURRENCY_CODE)
            .from(LOAN_INSIDER)
            .join(ORGANISATION)
            .on(ORGANISATION.ID.eq(LOAN_INSIDER.ORGANISATION_ID))
            .where(LOAN_INSIDER.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_INSIDER.MEMBER_ID.eq(memberId))
            .orderBy(LOAN_INSIDER.EFFECTIVE_FROM, LOAN_INSIDER.ID)
            .fetch {
                val entry = it.value1()
                MemberHolding(
                    kind = "INSIDER_REGISTER",
                    accountNumber = null,
                    openedOn = checkNotNull(entry.effectiveFrom),
                    closedOn = entry.endsOn.takeIf { entry.endedBy != null },
                    currencyCode = checkNotNull(it.value2()),
                    balance = BigDecimal.ZERO,
                    entries = emptyList(),
                    notes =
                        listOfNotNull(
                            entry.capacity,
                            entry.relationship,
                            entry.status,
                            entry.decisionReason,
                        ),
                )
            }

    /**
     * Forgets the relationship and a rejection's reason on every entry of the member, and the
     * relationship on every entry of somebody related to them. The rest is ids and dates, which
     * the society keeps to show who was an insider when a loan was decided.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(LOAN_INSIDER)
            .set(
                LOAN_INSIDER.RELATIONSHIP,
                DSL
                    .`when`(LOAN_INSIDER.RELATIONSHIP.isNotNull, InsiderRelationship.OTHER.name)
                    .otherwise(LOAN_INSIDER.RELATIONSHIP),
            ).set(
                LOAN_INSIDER.DECISION_REASON,
                DSL
                    .`when`(LOAN_INSIDER.STATUS.eq(DecisionStatus.REJECTED.name), ERASED_REASON)
                    .otherwise(LOAN_INSIDER.DECISION_REASON),
            ).set(LOAN_INSIDER.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_INSIDER.UPDATED_BY, actorId)
            .set(LOAN_INSIDER.ROW_VERSION, LOAN_INSIDER.ROW_VERSION.plus(1))
            .where(LOAN_INSIDER.ORGANISATION_ID.eq(organisationId))
            .and(
                LOAN_INSIDER.MEMBER_ID
                    .eq(memberId)
                    .or(LOAN_INSIDER.RELATED_TO_MEMBER_ID.eq(memberId)),
            ).execute()
    }

    private companion object {
        const val ERASED_REASON = "[erased]"
    }
}
