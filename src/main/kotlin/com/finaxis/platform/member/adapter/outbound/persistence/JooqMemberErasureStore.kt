package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.member.application.privacy.ErasureMember
import com.finaxis.platform.member.application.privacy.ExpiredRecord
import com.finaxis.platform.member.application.privacy.ExpiredRecordPage
import com.finaxis.platform.member.application.privacy.ExpiredRecordSearch
import com.finaxis.platform.member.application.privacy.MemberErasureStore
import com.finaxis.platform.member.application.privacy.SigningFor
import com.finaxis.platform.member.domain.ErasureSubject
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.MemberRecord as MemberRow

/** What erasure reads of the register. Every statement is restricted to one tenant. */
@Component
class JooqMemberErasureStore(
    private val dsl: DSLContext,
) : MemberErasureStore {
    override fun lock(
        organisationId: UUID,
        memberId: UUID,
    ): ErasureMember? = one(organisationId, memberId).forUpdate().fetchOne()?.let(::member)

    override fun find(
        organisationId: UUID,
        memberId: UUID,
    ): ErasureMember? = one(organisationId, memberId).fetchOne()?.let(::member)

    override fun signingFor(
        organisationId: UUID,
        memberId: UUID,
    ): List<SigningFor> =
        dsl
            .select(MEMBER_SIGNATORY.ID, MEMBER.ID, MEMBER.HOME_BRANCH_ID)
            .from(MEMBER_SIGNATORY)
            .join(MEMBER)
            .on(MEMBER.ORGANISATION_ID.eq(MEMBER_SIGNATORY.ORGANISATION_ID))
            .and(MEMBER.ID.eq(MEMBER_SIGNATORY.MEMBER_ID))
            .where(MEMBER_SIGNATORY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID.eq(memberId))
            .and(MEMBER_SIGNATORY.ENDED_AT.isNull)
            .orderBy(MEMBER.ID)
            .fetch {
                SigningFor(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                )
            }

    private fun one(
        organisationId: UUID,
        memberId: UUID,
    ) = dsl
        .selectFrom(MEMBER)
        .where(MEMBER.ORGANISATION_ID.eq(organisationId))
        .and(MEMBER.ID.eq(memberId))

    private fun member(row: MemberRow) =
        ErasureMember(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            homeBranchId = checkNotNull(row.homeBranchId),
            subject =
                ErasureSubject(
                    MemberStatus.valueOf(checkNotNull(row.status)),
                    row.exitedOn,
                    row.erasedAt != null,
                ),
            memberNumber = row.memberNumber,
            displayName = checkNotNull(row.displayName),
        )

    override fun expired(search: ExpiredRecordSearch): ExpiredRecordPage {
        // When the application was closed: the entry into its present, terminal state.
        val closedAt =
            DSL.field(
                DSL
                    .select(DSL.max(MEMBER_TRANSITION_LOG.CREATED_AT))
                    .from(MEMBER_TRANSITION_LOG)
                    .where(MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(MEMBER.ORGANISATION_ID))
                    .and(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(MEMBER.ID))
                    .and(MEMBER_TRANSITION_LOG.STATUS_TO.eq(MEMBER.STATUS)),
            )
        val cutoff =
            search.applicationsBefore
                .plusDays(1)
                .atStartOfDay()
                .atOffset(ZoneOffset.UTC)
        val application =
            MEMBER.STATUS
                .`in`(MemberStatus.REJECTED.name, MemberStatus.WITHDRAWN.name)
                .and(closedAt.lt(cutoff))
        val former: LocalDate? = search.exitedUntil
        val where =
            MEMBER.ORGANISATION_ID
                .eq(search.organisationId)
                .and(MEMBER.ERASED_AT.isNull)
                .and(
                    former?.let {
                        application.or(
                            MEMBER.STATUS.eq(MemberStatus.EXITED.name).and(MEMBER.EXITED_ON.le(it)),
                        )
                    } ?: application,
                )
        return ExpiredRecordPage(
            items =
                dsl
                    .select(
                        MEMBER.ID,
                        MEMBER.STATUS,
                        MEMBER.EXITED_ON,
                        closedAt,
                        MEMBER.MEMBER_NUMBER,
                        MEMBER.DISPLAY_NAME,
                    ).from(MEMBER)
                    .where(where)
                    .orderBy(MEMBER.ID)
                    .limit(search.size)
                    .offset(search.page.toLong() * search.size)
                    .fetch { row ->
                        ExpiredRecord(
                            memberId = checkNotNull(row.value1()),
                            memberNumber = row.value5(),
                            displayName = checkNotNull(row.value6()),
                            memberStatus = checkNotNull(row.value2()),
                            closedOn = row.value3() ?: checkNotNull(row.value4()).toLocalDate(),
                        )
                    },
            totalItems = dsl.fetchCount(MEMBER, where).toLong(),
        )
    }
}
