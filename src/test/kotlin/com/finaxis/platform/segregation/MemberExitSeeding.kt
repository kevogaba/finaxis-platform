package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.DSLContext
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Makes the admitted [member] a leaver with an open expulsion. */
fun DSLContext.seedExit(
    organisation: UUID,
    admin: UUID,
    member: MemberRecord,
    marker: String,
): Map<ResourceKind, UUID> =
    mapOf(
        ResourceKind.EXITING_MEMBER to member.id,
        ResourceKind.MEMBER_EXIT to
            openExit(organisation, admin, member, "EXPELLED", "$marker resolution"),
    )

/** Records the death of the admitted [member], whose exit stays open (#561). */
fun DSLContext.seedDeath(
    organisation: UUID,
    admin: UUID,
    member: MemberRecord,
): Map<ResourceKind, UUID> {
    openExit(organisation, admin, member, "DECEASED", null)
    return mapOf(ResourceKind.DECEASED_MEMBER to member.id)
}

private fun DSLContext.openExit(
    organisation: UUID,
    admin: UUID,
    member: MemberRecord,
    kind: String,
    resolution: String?,
): UUID {
    update(MEMBER)
        .set(MEMBER.STATUS, MemberStatus.EXITING.name)
        .where(MEMBER.ID.eq(member.id))
        .execute()
    return checkNotNull(
        insertInto(MEMBER_EXIT)
            .set(MEMBER_EXIT.ORGANISATION_ID, organisation)
            .set(MEMBER_EXIT.MEMBER_ID, member.id)
            .set(MEMBER_EXIT.EXIT_KIND, kind)
            .set(MEMBER_EXIT.NOTICE_GIVEN_ON, LocalDate.of(2026, 1, 2))
            .set(MEMBER_EXIT.EFFECTIVE_ON, LocalDate.of(2026, 1, 2))
            .set(MEMBER_EXIT.PREVIOUS_STATUS, "ACTIVE")
            .set(MEMBER_EXIT.RESOLUTION_REFERENCE, resolution)
            .set(MEMBER_EXIT.STATUS, "REQUESTED")
            .set(MEMBER_EXIT.REQUESTED_BY, admin)
            .set(MEMBER_EXIT.CREATED_AT, OffsetDateTime.now())
            .set(MEMBER_EXIT.UPDATED_AT, OffsetDateTime.now())
            .returning(MEMBER_EXIT.ID)
            .fetchOne()
            ?.id,
    )
}
