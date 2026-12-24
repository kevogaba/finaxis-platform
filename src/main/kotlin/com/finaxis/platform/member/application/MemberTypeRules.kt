package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Which kinds of member the by-laws admit (ADR 0062 D5). */
@Component
class MemberTypeRules(
    private val bylaws: SocietyPolicy,
) {
    /**
     * Refuses unless the by-laws in force on [date] list [type]. With none in force it refuses as
     * [SocietyPolicy.forTenant] does.
     */
    fun requireAllowed(
        organisationId: UUID,
        type: MemberType,
        date: LocalDate,
    ) {
        if (type !in bylaws.forTenant(organisationId, date).allowedMemberTypes) {
            throw InvalidOperationException(
                code = MemberErrors.MEMBER_TYPE_NOT_ALLOWED,
                safeDetail = "The by-laws do not admit this kind of member.",
            )
        }
    }
}
