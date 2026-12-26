package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.member.application.MemberNumberStore
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** jOOQ adapter for the member counter and the taken-number check. */
@Component
class JooqMemberNumberStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : MemberNumberStore {
    override fun peekNext(organisationId: UUID): Long =
        dsl
            .select(REFERENCE_SEQUENCE.NEXT_VALUE)
            .from(REFERENCE_SEQUENCE)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
            .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq(ReferenceSequences.SACCO_MEMBER))
            .fetchOne(REFERENCE_SEQUENCE.NEXT_VALUE) ?: 1L

    override fun takeNext(organisationId: UUID): Long =
        ReferenceSequences.next(dsl, organisationId, ReferenceSequences.SACCO_MEMBER, now())

    override fun advanceTo(
        organisationId: UUID,
        atLeast: Long,
    ) = ReferenceSequences.advanceTo(
        dsl,
        organisationId,
        ReferenceSequences.SACCO_MEMBER,
        atLeast,
        now(),
    )

    override fun isTaken(
        organisationId: UUID,
        memberNumber: String,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(MEMBER)
                .where(MEMBER.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER.MEMBER_NUMBER.eq(memberNumber)),
        )

    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)
}
